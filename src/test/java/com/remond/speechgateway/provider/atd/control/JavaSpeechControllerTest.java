package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.llm.ModelHttpException;
import com.remond.speechgateway.provider.atd.inference.AcousticInference;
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
import static com.remond.speechgateway.provider.atd.control.VoiceChannel.Action.*;

@Timeout(8)
class JavaSpeechControllerTest {
    private static final Map<String,Object> INPUT=Map.of("text","应该怎么做？","context_version",4L);
    private static final ModelProfile PROFILE=new ModelProfile("phone",1,URI.create("http://127.0.0.1:19400/chat/completions"),
            "fixture","",2000,128,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,BigDecimal.ZERO,false);
    private static final String ANSWER="好的，沿街直走。后面有一条小路。";
    private final BlockingQueue<Runnable> queue=new LinkedBlockingQueue<>();
    private final List<Map<String,Object>> events=new ArrayList<>();
    private final Fixture fixture=new Fixture();
    private final JavaSpeechController controller=new JavaSpeechController(fixture,fixture,p->fixture,queue::add,events::add);

    private static final class Fixture implements LanguageModel, VoiceStore, AcousticInference {
        volatile int calls, synths, closes;
        boolean failClose;
        volatile boolean failCheck, failText, empty, failFirst, failConfig;
        volatile StoreException.Reason loadError,reserveError;
        volatile IOException serviceError;
        volatile String sentence;
        volatile CountDownLatch pause, holdReserve;
        final CountDownLatch reserving=new CountDownLatch(1);
        volatile String body=ANSWER;
        volatile Finish finish=Finish.STOP;
        final CountDownLatch started=new CountDownLatch(1);
        @Override public void check() throws IOException { if (failCheck) throw new IOException(); }
        @Override public ModelProfile load() {
            if (loadError!=null) throw new StoreException(loadError);
            if (failConfig) throw new IllegalStateException();
            return PROFILE;
        }
        @Override public Reservation reserve(ModelProfile p,String id,String request,long bound) {
            if (reserveError!=null) throw new StoreException(reserveError);
            reserving.countDown();
            if (holdReserve!=null) {
                try { if (!holdReserve.await(3,TimeUnit.SECONDS)) throw new IllegalStateException(); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return new Reservation(p.name(),id,request,BigDecimal.ONE);
        }
        @Override public void settle(Reservation r,Usage u) {}
        @Override public String recognize(byte[] data,boolean shortText) { return "转写"; }
        @Override public byte[] synthesize(String text,String lang,double speed) throws IOException {
            sentence=text;
            int count=++synths;
            started.countDown();
            try {
                if (pause!=null && !pause.await(3,TimeUnit.SECONDS)) throw new IOException();
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(); }
            if (failFirst && count==1) throw new IOException();
            return new byte[]{1,2};
        }
        @Override public Call prepare(List<Map<String,String>> messages) {
            return new Call() {
                public long inputBound() { return 64; }
                public boolean mayHaveSent() { return true; }
                public Tokens tokens() { return new Tokens(20,3); }
                public void cancel() {}
                public Finish execute(Consumer<String> accept) throws IOException {
                    calls++;
                    if (serviceError!=null) throw serviceError;
                    if (failText) throw new IOException();
                    if (!empty) accept.accept(body);
                    return finish;
                }
            };
        }
        @Override public void close() {
            closes++;
            if (failClose) throw new IllegalStateException("stage-" + closes);
        }
    }

    @Test void modelAndAcousticsCloseIndependentlyAndPreserveBothFailures() throws Exception {
        open();
        fixture.failClose = true;
        var error = assertThrows(IllegalStateException.class, controller::close);
        assertEquals("stage-1", error.getMessage());
        assertEquals(1, error.getSuppressed().length);
        assertEquals("stage-2", error.getSuppressed()[0].getMessage());
        controller.close();
        assertEquals(2, fixture.closes);
    }

    @AfterEach void close() {
        if (fixture.pause!=null) fixture.pause.countDown();
        controller.close();
    }
    private void drain(BooleanSupplier ready) throws Exception {
        while (!ready.getAsBoolean()) {
            Runnable task=queue.poll(3,TimeUnit.SECONDS);
            assertNotNull(task,()->"missing event "+types());
            task.run();
        }
    }
    private List<Object> types() { return events.stream().map(e->e.get("type")).toList(); }
    private Map<String,Object> event(String type) {
        return events.stream().filter(e->e.get("type").equals(type)).findFirst().orElseThrow();
    }
    private void open() throws Exception {
        open("",true);
    }
    private void open(String binding,boolean preview) throws Exception {
        controller.open(new VoiceChannel.Settings("请用普通话回答。",binding,0,true,preview,true,
                true,true,false,true,true,true));
        drain(()->!events.isEmpty());
    }

    private void measuredDraft(boolean preview) throws Exception {
        open("a".repeat(64),preview);
        fixture.body="先检查外包装";
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("model.timing"));
        // 这些正文在增量阶段都不能产生候选，清算和计时之后才是模型结束回调。
        assertEquals(0,fixture.synths);
        Runnable finish=queue.poll(2,TimeUnit.SECONDS);
        assertNotNull(finish);
        finish.run();
    }

    @Test void protocolOrBillingFailureCannotOpenTheCall() throws Exception {
        fixture.failCheck=true;
        open();
        assertEquals(List.of("error"),types());
        assertEquals("atd_inference",event("error").get("reason"));
        assertEquals(0,fixture.calls);
    }

    @Test void missingConfigurationNeverSelectsLegacy() throws Exception {
        fixture.failConfig=true;
        open();
        assertEquals(List.of("error"),types());
        assertEquals("atd_configuration",event("error").get("reason"));
        assertThrows(IllegalStateException.class,()->controller.reply(START,1,1,0,INPUT));
    }

    @Test void knownInsufficientBudgetRefusesAdmissionWithoutSpeechOrRequest() throws Exception {
        fixture.loadError=StoreException.Reason.BUDGET;
        open();
        assertEquals(List.of(Map.of("type","error","reason","atd_budget")),events);
        assertEquals(0,fixture.calls);
        assertEquals(0,fixture.synths);
    }

    @Test void staleDraftRefusesFurtherRequestsAndSynthesizesOneLocalNotice() throws Exception {
        open();
        fixture.reserveError=StoreException.Reason.STALE_PROFILE;
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("call.failed"));
        controller.reply(COMMIT,1,1,100,INPUT);
        controller.reply(START,2,1,200,INPUT);
        drain(()->types().contains("notice.pcm"));
        assertEquals("atd_stale_profile",event("call.failed").get("reason"));
        assertEquals(List.of("ready","call.failed","notice.pcm"),types());
        assertEquals("抱歉，服务暂时不可用，请稍后再拨。",fixture.sentence);
        assertEquals(1,fixture.synths);
        assertEquals(0,fixture.calls);
    }

    @Test void authenticationFailureDoesNotRetryEvenWhenLocalNoticeFails() throws Exception {
        open();
        fixture.serviceError=new ModelHttpException(401);
        fixture.failFirst=true;
        controller.reply(START,1,1,0,INPUT);
        drain(()->types().contains("notice.failed"));
        assertEquals("atd_model_auth",event("call.failed").get("reason"));
        assertEquals(List.of("ready","usage","call.failed","notice.failed"),types());
        assertEquals(1,fixture.synths);
        assertEquals(1,fixture.calls);
    }

    @Test void transientUpstreamFailureResetsAfterGoodReplyAndOnlyTwoConsecutiveFailuresEndCall() throws Exception {
        open();
        for (int i=1;i<=4;i++) {
            fixture.serviceError=i==2 ? null : new ModelHttpException(503);
            controller.reply(START,i,1,100*i,INPUT);
            long id=i;
            String expected=i==2 ? "reply.done" : "reply.failed";
            drain(()->events.stream().anyMatch(e->expected.equals(e.get("type")) && Long.valueOf(id).equals(e.get("id"))));
            controller.delivery(id,i==2);
        }
        drain(()->types().contains("notice.pcm"));
        assertEquals("atd_model_unavailable",event("call.failed").get("reason"));
        assertEquals(4L,event("call.failed").get("id"));
        assertEquals(4,fixture.calls);
        assertEquals(1,fixture.synths);
    }

    @Test void twoConsecutiveEmptyAnswersTerminateWithNoticeInsteadOfEndlessSilence() throws Exception {
        fixture.empty=true;
        open();
        controller.reply(START,1,1,0,INPUT);
        drain(()->types().contains("reply.done"));
        controller.delivery(1,false);
        controller.reply(START,2,1,0,INPUT);
        drain(()->types().stream().filter("reply.done"::equals).count()==2);
        controller.delivery(2,false);
        drain(()->types().contains("notice.pcm"));
        assertEquals("atd_model_unavailable",event("call.failed").get("reason"));
        assertEquals(2,fixture.calls);
        assertEquals(1,fixture.synths);
    }

    @Test void cancelledDraftUserInterruptionAndDuplicateResultsNeverCountAsFailure() throws Exception {
        open();
        controller.reply(PREPARE,1,1,0,INPUT);
        controller.cancel(1,true);
        controller.delivery(1,false);
        controller.reply(START,2,1,100,INPUT);
        controller.invalidate();
        controller.delivery(2,false);
        controller.reply(START,3,2,200,INPUT);
        controller.cancel(3,false);
        controller.delivery(3,false);
        fixture.serviceError=new ModelHttpException(503);
        controller.reply(START,4,2,300,INPUT);
        drain(()->types().contains("reply.failed"));
        controller.delivery(4,false);
        controller.delivery(4,false);
        assertFalse(types().contains("call.failed"));
        assertEquals(0,fixture.synths);
    }

    @Test void completedTextWithoutSoundDoesNotClearPriorFailure() throws Exception {
        open();
        fixture.serviceError=new ModelHttpException(503);
        controller.reply(START,1,1,0,INPUT);
        drain(()->types().contains("reply.failed"));
        controller.delivery(1,false);
        fixture.serviceError=null;
        controller.reply(START,2,1,100,INPUT);
        drain(()->types().contains("reply.done"));
        assertFalse(types().contains("call.failed"));
        controller.delivery(2,false);
        drain(()->types().contains("notice.pcm"));
        assertEquals("atd_model_unavailable",event("call.failed").get("reason"));
        assertEquals(2,fixture.calls);
        assertEquals(1,fixture.synths);
    }

    @Test void previewIsPrivateAndOnlyMatchingConfirmedSentenceCanBeHeard() throws Exception {
        open();
        fixture.pause=new CountDownLatch(1);
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("draft.first"));
        assertTrue(fixture.started.await(2,TimeUnit.SECONDS));
        assertFalse(types().contains("reply.segment"));
        assertFalse(types().contains("tts.pcm"));
        controller.reply(COMMIT,1,1,100,INPUT);
        drain(()->types().contains("reply.done"));
        String clause=(String)event("reply.segment").get("text");
        assertThrows(IllegalArgumentException.class,()->controller.synthesize(1,"另一段话。"));
        controller.synthesize(1,clause);
        controller.cancel(1,true);
        fixture.pause.countDown();
        drain(()->types().contains("tts.pcm"));
        assertEquals("join",event("tts.pcm").get("draft_audio"));
        assertArrayEquals(new byte[]{1,2},(byte[])event("tts.pcm").get("pcm"));
        assertEquals(1,fixture.calls);
        assertEquals(1,fixture.synths);
        assertTrue(types().contains("draft.reuse"));
        assertFalse(types().contains("draft.audio"));
    }

    @Test
    void defaultDoesNotPreRenderUnpunctuatedDraft() throws Exception {
        measuredDraft(true);
        controller.reply(COMMIT,1,1,60,INPUT);
        controller.synthesize(1,fixture.body);
        drain(()->types().contains("tts.pcm"));
        assertEquals("no_clause",event("draft.audio").get("reason"));
        assertEquals("",event("tts.pcm").get("draft_audio"));
        assertEquals(1,fixture.synths);
    }

    @Test
    void lengthStopCannotPrepareUnfinishedTail() throws Exception {
        fixture.finish=LanguageModel.Finish.LENGTH;
        measuredDraft(true);
        controller.reply(COMMIT,1,1,60,INPUT);
        String allowed=(String)event("reply.segment").get("text");
        assertNotEquals(fixture.body,allowed);
        controller.synthesize(1,allowed);
        drain(()->types().contains("tts.pcm"));
        assertEquals("no_clause",event("draft.audio").get("reason"));
        assertEquals(1,fixture.synths);
    }

    @Test
    void disabledPreviewDoesNotEmitCandidateDiagnostics() throws Exception {
        measuredDraft(false);
        controller.reply(COMMIT,1,1,60,INPUT);
        controller.synthesize(1,fixture.body);
        drain(()->types().contains("tts.pcm"));
        assertEquals("",event("tts.pcm").get("draft_audio"));
        assertFalse(types().contains("draft.audio"));
        assertEquals(1,fixture.synths);
    }

    @Test void failedPreviewCanOnlyRetryLocalSynthesisAfterAuthorization() throws Exception {
        fixture.failFirst=true;
        open();
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("draft.first"));
        controller.reply(COMMIT,1,1,20,INPUT);
        drain(()->types().contains("reply.done"));
        controller.synthesize(1,(String)event("reply.segment").get("text"));
        drain(()->types().contains("tts.pcm"));
        assertEquals("fallback",event("tts.pcm").get("draft_audio"));
        assertEquals(2,fixture.synths);
        assertEquals(1,fixture.calls);
    }

    @Test void errorDuringDraftCannotRebillSameQuestionOnCommit() throws Exception {
        fixture.failText=true;
        open();
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("draft.failed"));
        fixture.failText=false;
        controller.reply(START,1,1,120,INPUT);
        controller.reply(START,1,1,140,INPUT);
        assertTrue(types().contains("reply.failed"));
        assertFalse(types().contains("reply.segment"));
        controller.reply(START,2,1,480,INPUT);
        drain(()->types().contains("reply.done"));
        assertEquals(2,fixture.calls);
        assertEquals(2L,event("reply.done").get("id"));
    }

    @Test void changedContextNeverReusesAnOldDraftAndLateAudioIsDiscarded() throws Exception {
        fixture.pause=new CountDownLatch(1);
        open("a".repeat(64),true);
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("draft.first"));
        assertTrue(fixture.started.await(2,TimeUnit.SECONDS));
        controller.reply(COMMIT,1,1,20,Map.of("text",INPUT.get("text"),"context_version",5L));
        assertEquals("unauthorized",event("draft.audio").get("reason"));
        assertEquals(1,types().stream().filter("draft.audio"::equals).count());
        fixture.pause.countDown();
        drain(()->types().contains("reply.done"));
        assertTrue(types().contains("draft.miss"));
        assertEquals(2,fixture.calls);
        controller.synthesize(1,(String)event("reply.segment").get("text"));
        controller.invalidate();
        controller.reply(START,2,2,500,INPUT);
        drain(()->events.stream().anyMatch(e->"reply.done".equals(e.get("type")) && Long.valueOf(2).equals(e.get("id"))));
        assertFalse(types().contains("tts.pcm"));
    }

    @Test void emptyOutputClosesOnlyThatTurn() throws Exception {
        fixture.empty=true;
        open();
        controller.reply(START,1,1,0,INPUT);
        drain(()->types().contains("reply.done"));
        assertEquals("empty",event("reply.done").get("finish"));
        assertFalse(types().contains("reply.segment"));
        controller.retire(1);
        fixture.empty=false;
        controller.reply(START,2,1,400,INPUT);
        drain(()->types().contains("reply.segment"));
        assertEquals(2L,event("reply.segment").get("id"));
    }

    @Test void withdrawnDraftMayRecheckCompleteTextButNeverResendOrReuseCancelledPcm() throws Exception {
        open();
        controller.reply(PREPARE,1,1,0,INPUT);
        drain(()->types().contains("usage"));
        // 读取清算后的完成回调，模拟已经得到完整文字，识别器随后短暂改写再恢复。
        Runnable finalCallback=queue.poll(2,TimeUnit.SECONDS);
        assertNotNull(finalCallback);
        finalCallback.run();
        while (!queue.isEmpty()) queue.remove().run();
        controller.cancel(1,true);
        controller.reply(START,1,1,300,INPUT);
        drain(()->types().contains("reply.done") || types().contains("reply.failed"));
        assertTrue(types().contains("reply.done"));
        assertEquals(1,fixture.calls);
        controller.synthesize(1,(String)event("reply.segment").get("text"));
        drain(()->types().contains("tts.pcm"));
        assertEquals("",event("tts.pcm").get("draft_audio"));
    }

    @Test void withdrawingBeforeSendDoesNotPreventFinalRequest() throws Exception {
        open();
        fixture.holdReserve=new CountDownLatch(1);
        try {
            controller.reply(PREPARE,1,1,0,INPUT);
            assertTrue(fixture.reserving.await(2,TimeUnit.SECONDS));
            controller.cancel(1,true);
            controller.reply(START,1,1,140,INPUT);
        } finally { fixture.holdReserve.countDown(); }
        drain(()->types().contains("reply.done"));
        assertEquals(1,fixture.calls);
    }

    @Test void lengthStopKeepsApprovedClauseAndDropsUnfinishedContinuation() throws Exception {
        open();
        fixture.body="先准备外套，然后";
        fixture.finish=LanguageModel.Finish.LENGTH;
        controller.reply(START,1,1,0,INPUT);
        drain(()->types().contains("reply.done") || types().contains("reply.failed"));
        assertFalse(types().contains("reply.failed"));
        assertEquals(List.of("先准备外套，","需要我接着说吗？"),events.stream()
                .filter(e->"reply.segment".equals(e.get("type"))).map(e->e.get("text")).toList());
        assertEquals("length",event("reply.done").get("finish"));
    }

    @Test void boundLocalDraftReuseIsDistinctFromNetworkUsageAndRequiresTheSameVersion() throws Exception {
        open("a".repeat(64),true);
        var request=Map.<String,Object>of("text","可以把电池托运吗？","context_version",5L);
        controller.reply(PREPARE,1,1,0,request);
        assertFalse(types().contains("reply.local.reuse"));
        controller.reply(COMMIT,1,1,100,request);
        assertEquals(1,types().stream().filter("reply.local.reuse"::equals).count());
        assertFalse(types().contains("draft.reuse"));
        controller.cancel(1,false);
        controller.reply(PREPARE,2,1,120,request);
        controller.reply(COMMIT,2,1,180,Map.of("text","可以把电池托运吗？","context_version",6L));
        assertEquals(1,types().stream().filter("reply.local.reuse"::equals).count());
        assertEquals(2,types().stream().filter("reply.local"::equals).count());
        assertEquals(0,fixture.calls);
        assertEquals(1,fixture.reserving.getCount());
    }

    @Test void localRepliesWaitForCommitAndDoNotReserveOrCallANetworkModel() throws Exception {
        open();
        fixture.reserveError=StoreException.Reason.BUDGET;
        var request=Map.<String,Object>of("text","靠窗能保证吗？","context_version",5L);
        controller.reply(PREPARE,1,1,0,request);
        assertEquals(List.of("ready"),types());
        controller.reply(COMMIT,1,1,100,request);
        controller.reply(COMMIT,1,1,110,request);
        assertEquals(List.of("ready","reply.local","reply.segment","reply.done"),types());
        var sentence=(String)event("reply.segment").get("text");
        assertTrue(sentence.startsWith("不能保证"));
        controller.synthesize(1,sentence);
        drain(()->types().contains("tts.pcm"));
        assertEquals(1,fixture.synths);
        assertEquals(0,fixture.calls);
        assertEquals(1,fixture.reserving.getCount());
        assertFalse(types().contains("call.failed"));
    }

    @Test void previewedLocalAudioCannotPlayUntilTheIdenticalCommit() throws Exception {
        fixture.pause=new CountDownLatch(1);
        open();
        var first=Map.<String,Object>of("text","靠窗能保证吗？","context_version",1L);
        controller.reply(PREPARE,1,1,0,first);
        assertTrue(fixture.started.await(2,TimeUnit.SECONDS));
        controller.reply(PREPARE,1,1,0,first);
        controller.synthesize(1,"不能保证座位安排，需要商家确认。");
        assertEquals(List.of("ready"),types());
        controller.reply(COMMIT,1,1,100,first);
        controller.synthesize(1,(String)event("reply.segment").get("text"));
        fixture.pause.countDown();
        drain(()->types().contains("tts.pcm"));
        assertEquals("join",event("tts.pcm").get("draft_audio"));
        assertEquals(0,fixture.calls);
        assertEquals(1,fixture.synths);
    }

    @Test void withdrawnAndRevisedLocalDraftsNeverLeakTheirPreview() throws Exception {
        open();
        var old=Map.<String,Object>of("text","靠窗能保证吗？","context_version",1L);
        var newer=Map.<String,Object>of("text","先不订了","context_version",2L,"transition","cancel",
                "constraints",Map.of("withdrawn",true));
        controller.reply(PREPARE,1,1,0,old);
        assertTrue(fixture.started.await(2,TimeUnit.SECONDS));
        controller.cancel(1,true);
        controller.reply(PREPARE,2,1,0,old);
        controller.reply(COMMIT,2,2,100,newer);
        var allowed=event("reply.segment").get("text");
        assertEquals("好的，不再继续。",allowed);
        assertThrows(IllegalArgumentException.class,()->controller.synthesize(2,"不能保证座位安排，需要商家确认。"));
        controller.synthesize(2,(String)allowed);
        drain(()->types().contains("tts.pcm"));
        assertEquals(allowed,event("tts.pcm").get("text"));
        assertEquals(0,fixture.calls);
        assertEquals(1,types().stream().filter("reply.segment"::equals).count());
        assertEquals(1,types().stream().filter("tts.pcm"::equals).count());
    }
}
