package com.remond.speechgateway.playbook.runtime;

import com.remond.speechgateway.playbook.Booking;
import com.remond.speechgateway.playbook.CallFlow;
import com.remond.speechgateway.playbook.FlowPort;
import com.remond.speechgateway.playbook.Playbook;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 真实电话与流程的唯一连接。业务请求回到本通队列，权限仍由流程编号和播放代次判定。 */
public final class LivePlaybook implements FlowPort, AutoCloseable {
    public interface Phone {
        void post(Runnable task);
        void speak(long id, String text);
        void interrupt(long id);
        void trace(String book, int version, String call, Event event);
        void finish();
    }

    private final PlaybookService service;
    private final Playbook book;
    private final String sessionId;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CallRecorder recorder;
    private Phone phone;
    private CallFlow flow;
    private volatile ScheduledFuture<?> inputTimer;
    private volatile Runnable leave;
    private volatile boolean leaveRequested;
    private volatile boolean started;
    private long atOnset;

    LivePlaybook(PlaybookService service, Playbook book, String number, String sessionId) {
        this.service = service;
        this.book = book;
        this.sessionId = sessionId;
        recorder = new CallRecorder(number, book);
    }

    public void bind(Phone phone, Booking booking) {
        this.phone = phone;
        flow = new CallFlow(book, this, booking);
    }

    public void answered() { if (!started && !closed.get()) { started = true; flow.start(); } }
    public void key(String key) { if (started) flow.key(key); }
    public void beginSpeech() { atOnset = flow.confirmation(); }
    public void commit(String text) { if (started) flow.speech(text, atOnset); }
    public void suspendControl() { if (started) flow.suspendControl(); }
    public void resumeControl() { if (started) flow.resumeControl(); }
    public void paused() { if (started) flow.pause(); }
    public void sent(long prompt) { flow.delivered(prompt); }
    public void interrupted(long prompt) { flow.interrupted(prompt); }

    @Override public long nowMillis() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
    @Override public void say(long prompt, String text) { if (!closed.get()) phone.speak(prompt, text); }
    @Override public void cancelAudio(long prompt) { phone.interrupt(prompt); }

    @Override public void timer(long token, long delayMs) {
        if (inputTimer != null) inputTimer.cancel(false);
        if (token == 0 || closed.get()) return;
        inputTimer = service.deadlines.schedule(() -> post(() -> flow.timeout(token)), delayMs, TimeUnit.MILLISECONDS);
        if (closed.get()) inputTimer.cancel(false);
    }

    private void post(Runnable task) {
        if (!closed.get()) phone.post(() -> { if (!closed.get()) task.run(); });
    }

    @Override public void request(Request request) {
        if (closed.get()) return;
        long token = request.token();
        if (request.action() == Action.TRANSFER) {
            leaveRequested = false;
            try { service.worker(() -> transfer(token)); }
            catch (RejectedExecutionException full) { post(() -> flow.seat(token, "busy", "capacity")); }
            return;
        }
        // 超时只撤销本次回答，写请求可能已经送达。正式回执晚到仍独立归档。
        var claimed = new AtomicBoolean();
        var timeout = service.deadlines.schedule(() -> {
            boolean notStarted = claimed.compareAndSet(false, true);
            String outcome = !notStarted && request.action() == Action.SUBMIT ? "unknown" : "unavailable";
            post(() -> flow.result(token, outcome, notStarted ? "queue_timeout" : "timeout"));
        }, service.timeout(), TimeUnit.MILLISECONDS);
        try {
            service.worker(() -> {
                try {
                    if (!claimed.compareAndSet(false, true) || closed.get() && request.action() == Action.LOOKUP) return;
                    var response = service.execute(recorder.id() + "-" + token, request);
                    post(() -> flow.result(token, response.outcome(), response.reason()));
                } catch (RuntimeException error) {
                    post(() -> flow.result(token, request.action() == Action.SUBMIT ? "unknown" : "unavailable", "failure"));
                } finally {
                    timeout.cancel(false);
                }
            });
        } catch (RejectedExecutionException full) {
            timeout.cancel(false);
            post(() -> flow.result(token, "unavailable", "capacity"));
        }
    }

    private void transfer(long token) {
        try {
            var seats = service.seats();
            if (seats == null || !seats.available() || closed.get()) {
                post(() -> flow.seat(token, "unavailable", "no_seat"));
                return;
            }
            Runnable exit = seats.request(sessionId, (state, reason) -> post(() -> {
                if (!Set.of("queued", "answering", "bridged").contains(state)) leave = null;
                flow.seat(token, state, reason);
            }));
            leave = exit;
            if (leaveRequested || closed.get()) exit.run();
        } catch (RuntimeException error) {
            post(() -> flow.seat(token, "unavailable", "not_admitted"));
        }
    }

    @Override public void cancelSeat(long token) {
        leaveRequested = true;
        var exit = leave;
        if (exit != null) {
            try { service.worker(exit); }
            catch (RejectedExecutionException full) {
                // 呼控也有独立的排队时限，不在电话线程内等待呼控锁。
                service.deadlines.schedule(() -> post(() -> cancelSeat(token)), 100, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override public void trace(Event event) {
        recorder.event(event);
        phone.trace(book.id(), book.version(), recorder.id(), event);
    }

    @Override public void hangup() { phone.finish(); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        var timer = inputTimer;
        if (timer != null) timer.cancel(false);
        if (started) service.complete(recorder.finish());
    }
}
