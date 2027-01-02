package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.provider.atd.store.ModelProfile;
import com.remond.speechgateway.provider.atd.store.Reservation;
import com.remond.speechgateway.provider.atd.store.StoreException;
import com.remond.speechgateway.provider.atd.store.Usage;
import com.remond.speechgateway.provider.atd.store.VoiceStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** 保留真实文字工作线程，手动推进会话事件队列，控制推理、取消和清算的先后。 */
@Timeout(12)
class MeteredModelTest {
    private static final ModelProfile PROFILE = new ModelProfile("voice", 1,
            URI.create("http://127.0.0.1:19400/v1/chat/completions"), "mock", "", 15000, 80,
            new BigDecimal("1"), new BigDecimal("2"), BigDecimal.ONE, BigDecimal.ZERO, false);
    private static final List<Map<String,String>> MESSAGES = List.of(Map.of("role","user","content","请继续"));
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final List<Map<String,Object>> events = new ArrayList<>();
    private final Book book = new Book();
    private final Provider provider = new Provider();
    private final MeteredModel model = new MeteredModel(book, profile -> provider, callbacks::add, events::add);

    @AfterEach void close() { model.close(); }

    private void drainUntil(BooleanSupplier done) throws InterruptedException {
        while (!done.getAsBoolean()) {
            Runnable callback = callbacks.poll(3, TimeUnit.SECONDS);
            assertNotNull(callback, "未收到会话回调");
            callback.run();
        }
    }

    private void open() throws InterruptedException {
        open(false);
    }

    private void open(boolean observe) throws InterruptedException {
        var results = new ArrayList<CallFailure>();
        model.open(observe,results::add);
        drainUntil(() -> !results.isEmpty());
        assertNull(results.get(0));
        assertEquals(observe,provider.measured);
    }

    private static final class Reply implements MeteredModel.Reply {
        final List<String> received = new ArrayList<>();
        LanguageModel.Finish finish;
        String error;

        public void delta(String text) { received.add(text); }
        public void finish(LanguageModel.Finish reason) { finish = reason; }
        public void failed(String reason) { error = reason; }
        boolean done() { return finish != null || error != null; }
    }

    private Reply run(long id, boolean draft) throws InterruptedException {
        var reply = new Reply();
        model.start(id, draft, MESSAGES, reply);
        drainUntil(reply::done);
        return reply;
    }

    private static final class Book implements VoiceStore {
        final List<Reservation> held = new ArrayList<>();
        final List<Usage> settled = new ArrayList<>();
        final CountDownLatch settling = new CountDownLatch(1);
        Runnable reserving = () -> {};
        boolean deny, broken, unavailable;

        public ModelProfile load() {
            if (unavailable) throw new StoreException(StoreException.Reason.DISABLED);
            return PROFILE;
        }

        public Reservation reserve(ModelProfile profile, String callId, String requestId, long input) {
            if (deny) throw new StoreException(StoreException.Reason.BUDGET);
            var value = new Reservation(profile.name(), callId, requestId, profile.charge(input, profile.maxOutputTokens()));
            held.add(value);
            reserving.run();
            return value;
        }

        public void settle(Reservation reservation, Usage usage) {
            if (!reservation.equals(held.get(settled.size()))) throw new IllegalStateException("预占编号与清算不一致");
            settled.add(usage);
            settling.countDown();
            if (broken) throw new StoreException(StoreException.Reason.DATABASE);
        }
    }

    private static final class Provider implements LanguageModel {
        int prepared, warmed, closed;
        boolean prepareError, warmError, measured;
        Runnable warming = () -> {};
        Runnable closing = () -> {};
        Runnable enabling = () -> {};
        Invocation next = new Invocation();

        public void enableTiming() { measured=true; enabling.run(); }

        public Call prepare(List<Map<String,String>> messages) throws IOException {
            prepared++;
            if (prepareError) throw new IOException("private request");
            Invocation result = next;
            result.measured=measured;
            next = new Invocation();
            return result;
        }

        public void warm() throws IOException {
            warmed++;
            warming.run();
            if (warmError) throw new IOException("private transport");
        }

        public void close() { closed++; closing.run(); }
    }

    private static final class Invocation implements LanguageModel.Call {
        volatile boolean cancelled;
        int executions;
        boolean sent = true;
        boolean error;
        boolean measured;
        LanguageModel.TransportTiming transport;
        Runnable afterDelta = () -> {};
        Runnable cancelling = () -> {};
        String firstDelta="先回答";
        LanguageModel.Tokens usage = new LanguageModel.Tokens(8, 4);
        LanguageModel.Finish reason = LanguageModel.Finish.STOP;

        public long inputBound() { return 40; }
        public LanguageModel.Finish execute(Consumer<String> onText) throws IOException {
            executions++;
            if (measured && sent) transport=new LanguageModel.TransportTiming(System.nanoTime(),null);
            if (error) throw new IOException("private provider data");
            onText.accept("");
            onText.accept(firstDelta);
            afterDelta.run();
            onText.accept("这个问题");
            return reason;
        }

        public void cancel() { cancelled = true; cancelling.run(); }
        public LanguageModel.TransportTiming transportTiming() { return transport; }
        public boolean mayHaveSent() { return executions > 0 && sent; }
        public LanguageModel.Tokens tokens() { return usage; }
    }

    /** 直到测试线程放行前保持当前工作在途。 */
    private static final class Pause implements Runnable, AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        volatile boolean interrupted;

        public void run() {
            entered.countDown();
            try {
                if (!release.await(6, TimeUnit.SECONDS)) throw new IllegalStateException("未放行在途请求");
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.currentThread().interrupt();
            }
        }

        void reached() throws InterruptedException { assertTrue(entered.await(3, TimeUnit.SECONDS)); }
        public void close() { release.countDown(); }
    }

    private void checkUsage(int index, long id, boolean draft, Usage usage, String usd) {
        assertEquals(usage, book.settled.get(index));
        var event = events.get(index);
        assertEquals("usage", event.get("type"));
        assertEquals(id, event.get("id"));
        assertEquals(draft, event.get("draft"));
        assertEquals(usage.state() != Usage.State.UNKNOWN, event.get("confirmed"));
        assertEquals(usage.inputTokens(), event.get("input"));
        assertEquals(usage.outputTokens(), event.get("output"));
        assertEquals(0, new BigDecimal(usd).compareTo((BigDecimal) event.get("usd")));
    }

    @Test void settlesActualTokensAndPreservesOneCallAcrossRequests() throws Exception {
        open();
        provider.next.reason = LanguageModel.Finish.LENGTH;
        var first = run(7, true);
        assertEquals(LanguageModel.Finish.LENGTH, first.finish);
        assertNull(first.error);
        assertEquals(List.of("先回答", "这个问题"), first.received);
        checkUsage(0, 7, true, Usage.actual(8, 4), "0.000016");
        assertEquals(LanguageModel.Finish.STOP, run(8, false).finish);
        checkUsage(1, 8, false, Usage.actual(8, 4), "0.000016");
        assertEquals(2, provider.prepared);
        assertEquals(2, book.held.size());
        assertEquals(2, events.size());
        assertEquals(book.held.get(0).callId(), book.held.get(1).callId());
        assertNotEquals(book.held.get(0).requestId(), book.held.get(1).requestId());
        assertEquals(0, book.held.get(0).reservedUsd().compareTo(new BigDecimal("0.000200")));
    }

    private Map<?,?> timing(int index,long id) {
        var row=events.get(index);
        assertEquals("model.timing",row.get("type"));
        assertEquals(id,row.get("id"));
        var values=(Map<?,?>)row.get("timing");
        assertTrue(values.values().stream().allMatch(value->value instanceof Long n && n>=0));
        return values;
    }

    @Test void boundTestMeasuresOnlyActualOperationsAndConsumesWarmOutcomeOnce() throws Exception {
        open(true);
        try (var pause=new Pause()) {
            provider.warming=pause;
            assertTrue(model.warm());
            pause.reached();
        }
        assertEquals(LanguageModel.Finish.STOP,run(9,true).finish);
        checkUsage(0,9,true,Usage.actual(8,4),"0.000016");
        var first=timing(1,9);
        assertEquals(1L,first.get("draft"));
        assertEquals(1L,first.get("warm"));
        assertTrue(first.containsKey("warm_us"));
        assertTrue(first.containsKey("settle_us"));
        assertTrue((long)first.get("queue_us")+(long)first.get("reserve_us")<=(long)first.get("http_at_us"));
        assertTrue((long)first.get("http_at_us")<=(long)first.get("first_at_us"));
        assertFalse(first.containsKey("reused"));
        provider.next.error=true;
        assertEquals("model",run(10,false).error);
        var second=timing(3,10);
        assertEquals(0L,second.get("warm"));
        assertEquals(0L,second.get("draft"));
        assertFalse(second.containsKey("warm_us"));
        assertFalse(second.containsKey("first_at_us"));
        assertEquals(1,provider.warmed);
        assertEquals(2,provider.prepared);
    }

    @Test void rejectedReservationNeverClaimsTransportOrSettlement() throws Exception {
        open(true);
        provider.warmError=true;
        try (var pause=new Pause()) {
            provider.warming=pause;
            assertTrue(model.warm());
            pause.reached();
        }
        book.deny=true;
        assertEquals("atd_budget",run(101,false).error);
        var fields=timing(0,101);
        assertEquals(2L,fields.get("warm"));
        assertEquals(java.util.Set.of("queue_us","reserve_us","draft","warm","warm_us"),fields.keySet());
        assertEquals("call.failed",events.get(1).get("type"));
    }

    @Test void missingStreamUsageKeepsOriginalReservation() throws Exception {
        open();
        provider.next.usage = null;
        assertEquals(LanguageModel.Finish.STOP, run(11, false).finish);
        checkUsage(0, 11, false, Usage.unknown(), "0.000200");
    }

    @Test void withdrawingWhileReservingDoesNotSendAndReleasesOnlyThisDraft() throws Exception {
        open();
        var draft = new Reply();
        var first = provider.next;
        try (var pause = new Pause()) {
            book.reserving = pause;
            var request = model.start(12, true, MESSAGES, draft);
            pause.reached();
            request.cancel();
        }
        // 同一话轮允许重新提交，账本必须以不同请求编号分别计量。
        assertEquals(LanguageModel.Finish.STOP, run(12, false).finish);
        assertTrue(first.cancelled);
        assertEquals(0, first.executions);
        assertFalse(draft.done());
        assertTrue(draft.received.isEmpty());
        checkUsage(0, 12, true, Usage.unsent(), "0");
        checkUsage(1, 12, false, Usage.actual(8, 4), "0.000016");
        assertNotEquals(book.held.get(0).requestId(), book.held.get(1).requestId());
    }

    @Test void leadingWhitespaceDoesNotLetTheWorkerCancelThePendingCue() throws Exception {
        open();
        var answer=new Reply();
        try (var pause=new Pause()) {
            provider.next.firstDelta=" \n";
            provider.next.afterDelta=pause;
            var request=model.start(33,false,MESSAGES,answer);
            pause.reached();
            assertTrue(answer.received.isEmpty());
            assertTrue(request.awaitingText());
        }
        drainUntil(answer::done);
        assertEquals(List.of(" \n","这个问题"),answer.received);
        checkUsage(0,33,false,Usage.actual(8,4),"0.000016");
    }

    @Test void queuedFirstTextYieldsTheCueBeforeTheCallReceivesItsNotification() throws Exception {
        open();
        var answer=new Reply();
        try (var pause=new Pause()) {
            provider.next.afterDelta=pause;
            var request=model.start(32,false,MESSAGES,answer);
            pause.reached();
            assertTrue(answer.received.isEmpty());
            assertFalse(request.awaitingText());
        }
        drainUntil(answer::done);
        assertEquals(List.of("先回答","这个问题"),answer.received);
        checkUsage(0,32,false,Usage.actual(8,4),"0.000016");
    }

    @Test void replacementSuppressesQueuedDeltasAndLateCompletionButKeepsOldCost() throws Exception {
        open();
        var draft = new Reply();
        var answer = new Reply();
        var old = provider.next;
        old.usage = null;
        try (var pause = new Pause()) {
            old.afterDelta = pause;
            model.start(14, true, MESSAGES, draft);
            pause.reached();
            assertFalse(model.warm());
            model.start(15, false, MESSAGES, answer);
        }
        drainUntil(answer::done);
        assertTrue(old.cancelled);
        assertEquals(1, old.executions);
        assertTrue(draft.received.isEmpty());
        assertFalse(draft.done());
        assertEquals(List.of("先回答", "这个问题"), answer.received);
        checkUsage(0, 14, true, Usage.unknown(), "0.000200");
        checkUsage(1, 15, false, Usage.actual(8, 4), "0.000016");
    }

    @Test void rapidReplacementSkipsQueuedDraftAndKeepsConfirmedCostOfInFlightRequest() throws Exception {
        open();
        var first = new Reply();
        var skipped = new Reply();
        var last = new Reply();
        try (var pause = new Pause()) {
            provider.next.afterDelta = pause;
            model.start(16, false, MESSAGES, first);
            pause.reached();
            model.start(17, true, MESSAGES, skipped);
            model.start(18, false, MESSAGES, last);
        }
        drainUntil(last::done);
        assertTrue(first.received.isEmpty());
        assertFalse(first.done());
        assertTrue(skipped.received.isEmpty());
        assertFalse(skipped.done());
        assertEquals(LanguageModel.Finish.STOP, last.finish);
        assertEquals(2, provider.prepared);
        assertEquals(2, book.held.size());
        assertEquals(2, book.settled.size());
        checkUsage(0, 16, false, Usage.actual(8, 4), "0.000016");
        checkUsage(1, 18, false, Usage.actual(8, 4), "0.000016");
    }

    @Test void hangupWhileReservingDoesNotInterruptAccounting() throws Exception {
        open();
        var reply = new Reply();
        var pending = provider.next;
        Pause pause = new Pause();
        try (pause) {
            book.reserving = pause;
            model.start(20, false, MESSAGES, reply);
            pause.reached();
            model.close();
            model.close();
        }
        assertTrue(book.settling.await(3, TimeUnit.SECONDS));
        assertFalse(pause.interrupted);
        assertEquals(1, provider.closed);
        assertTrue(pending.cancelled);
        assertEquals(0, pending.executions);
        assertEquals(List.of(Usage.unsent()), book.settled);
        assertFalse(model.warm());
    }

    @Test void cancellationFailureStillClosesProviderAndSettlesSentUsage() throws Exception {
        open();
        var reply = new Reply();
        var pending = provider.next;
        try (var pause = new Pause()) {
            pending.afterDelta = pause;
            pending.cancelling = () -> { throw new IllegalStateException("cancel"); };
            provider.closing = () -> { throw new IllegalStateException("provider"); };
            model.start(21, false, MESSAGES, reply);
            pause.reached();
            var failure = assertThrows(IllegalStateException.class, model::close);
            assertEquals("cancel", failure.getMessage());
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("provider", failure.getSuppressed()[0].getMessage());
            model.close();
            assertEquals(1, provider.closed);
        }
        assertTrue(book.settling.await(3, TimeUnit.SECONDS));
        assertEquals(List.of(Usage.actual(8, 4)), book.settled);
        assertFalse(reply.done());
    }

    @Test void closeWhileEnablingTimingDoesNotCloseModelTwice() throws Exception {
        var worker = new java.util.concurrent.atomic.AtomicReference<Thread>();
        try (var pause = new Pause()) {
            provider.enabling = () -> { worker.set(Thread.currentThread()); pause.run(); };
            model.open(true, failure -> fail("closed session"));
            pause.reached();
            try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var first = callers.submit(model::close);
                var other = callers.submit(model::close);
                first.get(2, TimeUnit.SECONDS);
                other.get(2, TimeUnit.SECONDS);
            }
        }
        worker.get().join(3000);
        assertFalse(worker.get().isAlive());
        assertEquals(1, provider.closed);
        assertTrue(callbacks.isEmpty());
    }

    @Test void failedSettlementBlocksFurtherModelUseWithoutRetry() throws Exception {
        open();
        book.broken = true;
        var failed = run(25, false);
        assertEquals("atd_settlement", failed.error);
        assertNull(failed.finish);
        var blocked = run(26, false);
        assertEquals("atd_settlement", blocked.error);
        assertTrue(blocked.received.isEmpty());
        assertEquals(1, provider.prepared);
        assertEquals(1, book.held.size());
        assertEquals(List.of(Usage.actual(8, 4)), book.settled);
        assertEquals(List.of(Map.of("type","call.failed","id",25L,"reason","atd_settlement")),events);
    }

    @Test void failedReleaseOfCancelledReservationBlocksPendingReplacementAndSignalsOnce() throws Exception {
        open();
        book.broken=true;
        var old=new Reply();
        var queued=new Reply();
        try (var pause=new Pause()) {
            book.reserving=pause;
            model.start(27,true,MESSAGES,old);
            pause.reached();
            model.start(28,false,MESSAGES,queued);
        }
        drainUntil(queued::done);
        assertFalse(old.done());
        assertEquals("atd_settlement",queued.error);
        assertEquals(1,provider.prepared);
        assertEquals(List.of(Usage.unsent()),book.settled);
        assertEquals(List.of(Map.of("type","call.failed","id",27L,"reason","atd_settlement")), events);
    }

    @Test void providerFailureBeforeOrAfterSendIsSanitizedAndNeverRetried() throws Exception {
        open();
        provider.next.error = true;
        provider.next.sent = false;
        provider.next.usage = null;
        assertEquals("model", run(30, false).error);
        checkUsage(0, 30, false, Usage.unsent(), "0");
        provider.next.error = true;
        provider.next.usage = null;
        assertEquals("model", run(31, false).error);
        checkUsage(1, 31, false, Usage.unknown(), "0.000200");
        provider.next.error = true;
        assertEquals("model", run(32, false).error);
        checkUsage(2, 32, false, Usage.actual(8, 4), "0.000016");
        assertEquals(3, provider.prepared);
        assertEquals(3, book.settled.size());
    }

    @Test void budgetDeniedDoesNotExecuteOrSettleAnUnreservedCall() throws Exception {
        open();
        book.deny = true;
        var call = provider.next;
        var reply = run(33, true);
        assertEquals("atd_budget", reply.error);
        assertEquals(0, call.executions);
        assertTrue(book.held.isEmpty());
        assertTrue(book.settled.isEmpty());
        assertEquals(List.of(Map.of("type","call.failed","id",33L,"reason","atd_budget")),events);
    }

    @Test void prepareFailureDoesNotReserveOrExposeProviderDetails() throws Exception {
        open();
        provider.prepareError = true;
        assertEquals("model", run(34, false).error);
        assertEquals(1, provider.prepared);
        assertTrue(book.held.isEmpty());
        assertTrue(events.isEmpty());
    }

    @Test void warmFailureDoesNotGenerateARequestOrBreakNextReply() throws Exception {
        assertFalse(model.warm());
        open();
        provider.warmError = true;
        try (var pause = new Pause()) {
            provider.warming = pause;
            assertTrue(model.warm());
            pause.reached();
            assertFalse(model.warm());
            assertTrue(book.held.isEmpty());
        }
        assertEquals(LanguageModel.Finish.STOP, run(35, false).finish);
        assertEquals(1, provider.warmed);
        assertEquals(1, provider.prepared);
        assertEquals(1, book.held.size());
    }

    @Test void disabledProfileRefusesInitializationWithoutPreparingARequest() throws Exception {
        book.unavailable = true;
        var results = new ArrayList<CallFailure>();
        model.open(false,results::add);
        drainUntil(() -> !results.isEmpty());
        assertEquals(List.of(CallFailure.DISABLED), results);
        assertFalse(model.warm());
        assertEquals(0, provider.prepared);
        assertTrue(book.held.isEmpty());
    }
}
