package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ListeningReport;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RecognitionWindowTest {
    private static final String MEASURE="窗台的宽度是三米，最应该买多宽？";
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final InferenceScheduler tasks = new InferenceScheduler(callbacks::add);
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final Model model = new Model();
    private RecognitionWindow window = new RecognitionWindow(model, tasks, events::add,
            new ConnectionHints(() -> false, false, false, false, false), false);

    private static final class Model implements AcousticInference {
        final List<byte[]> full = new ArrayList<>();
        final List<byte[]> brief = new ArrayList<>();
        boolean failNext;
        String fullReply,shortReply="等一下";
        CountDownLatch waitShort;

        @Override public String recognize(byte[] pcm, boolean shortAudio) throws IOException {
            if (shortAudio) {
                brief.add(pcm);
                if (waitShort!=null) {
                    try { waitShort.await(3,TimeUnit.SECONDS); }
                    catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IOException(stopped); }
                }
                if (shortReply==null) throw new IOException("短识别不可用");
                return shortReply;
            }
            full.add(pcm);
            if (failNext) {
                failNext = false;
                throw new IOException("synthetic");
            }
            return fullReply!=null ? fullReply : "主稿" + pcm.length / AudioHistory.FRAME;
        }

        @Override public void check() {}
        @Override public byte[] synthesize(String text, String language, double speed) {
            throw new AssertionError("识别不得调用合成");
        }
        @Override public void close() {}
    }

    @AfterEach void close() { tasks.close(); }

    private void feed(int frames, int level) {
        for (int i = 0; i < frames; i++) {
            byte[] pcm = new byte[AudioHistory.FRAME];
            for (int j = 0; j < pcm.length; j += 2) {
                pcm[j] = (byte) level;
                pcm[j + 1] = (byte) (level >> 8);
            }
            window.feed(pcm);
        }
    }

    private void deliver(int count) throws InterruptedException {
        for (int i = 0; i < count; i++) {
            Runnable callback = callbacks.poll(3, TimeUnit.SECONDS);
            assertNotNull(callback, "没有收到推理完成回调");
            callback.run();
        }
    }

    private List<Object> types() {
        return events.stream().map(e -> e.get("type")).toList();
    }

    @Test void reviewACompletedFirstPersonReportOnlyOnConsistentAudio() throws Exception {
        var pending=new PendingQuestion(tasks,model);
        var confirmed=new ArrayList<Boolean>();
        byte[] pcm=new byte[1400*32];
        model.shortReply="行，我已经记录好了。";
        assertTrue(pending.review(pcm,"星，我已经记录好了。",confirmed::add));
        deliver(1);
        assertTrue(pending.review(pcm.clone(),"星，我已经记录好了。",confirmed::add));
        assertEquals(List.of(true,true),confirmed);
        assertEquals(1,model.brief.size());
        model.shortReply="行，我记错了。";
        assertTrue(pending.review(new byte[1500*32],"星，我已经记录好了。",confirmed::add));
        deliver(1);
        assertFalse(confirmed.getLast());
        assertFalse(pending.review(new byte[2500*32],"星，我记录好了。",confirmed::add));
        assertFalse(pending.review(pcm,"好，我记录好了。",confirmed::add));
        assertFalse(pending.review(pcm,"mō",confirmed::add));
    }

    @Test void hearingOneVerbCannotTurnAnotherActionOrAQuestionIntoAssent() {
        for (String word:List.of("听清楚","抄好","听懂","记住","记录好","写下来")) {
            String said="我"+word+"了";
            assertTrue(ListeningReport.confirmed("您"+said,"您"+said));
            assertTrue(ListeningReport.confirmed("听"+said,"嗯，"+said+"。"));
            for (String s:List.of("没"+said,"帮"+said,"你"+said+"？","问"+said,"换"+said,
                    "我没有"+word+"。","我"+word+"了吗？","你"+said+"，但还有个问题。","你"+said+"，再说一遍。")) {
                assertFalse(ListeningReport.confirmed(s,said),s);
                assertFalse(ListeningReport.confirmed("呢"+said,s),s);
            }
        }
        assertFalse(ListeningReport.confirmed("听我写好了。","行，我记住了。"));
        assertFalse(ListeningReport.confirmed("星我抄好了。","星我抄好了。"));
        assertFalse(ListeningReport.confirmed("星我抄好了。",null));
    }

    @Test void anInFlightShortHintCannotUnilaterallyDismissAnUnansweredUtterance() throws Exception {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),true,false,true);
        // 用已明确的完成动作，保持主稿起音有歧义，先排普通重叠识别。
        model.fullReply="应，我已经听清楚了。";
        model.shortReply="嗯，我已经听清楚了。";
        model.waitShort=new CountDownLatch(1);
        window.open(1,0,true,false,true);
        feed(18,950);
        feed(4,0);
        try {
            deliver(1);
            assertTrue(events.isEmpty(),"主稿完成时普通短识别尚在途中，不能丢掉独立复核");
        } finally { model.waitShort.countDown(); }
        deliver(2);
        assertEquals("address",events.getLast().get("intent"));
        assertEquals(model.fullReply,events.getLast().get("text"));
        assertEquals(2,model.brief.size());
    }

    @Test void optionalContrastCannotLoseAnUnansweredQuestionsReviewOnTheSameAudio() throws Exception {
        var check=new PendingQuestion(tasks,model);
        var contrast=new WordContrast(model,tasks);
        var answers=new ArrayList<Boolean>();
        byte[] sound=new byte[1400*32];
        String words="应，我已经记录好了。";
        model.shortReply="嗯，我已经记录好了。";
        contrast.begin(1);
        contrast.observe("应，我已经记漏。",sound);
        contrast.observe(words,sound);
        assertTrue(contrast.ready());
        assertTrue(check.review(sound,words,answers::add));
        Runnable posted=callbacks.poll(2,TimeUnit.SECONDS);
        assertNotNull(posted);
        contrast.start(sound);
        posted.run();
        deliver(1);
        assertEquals(List.of(true),answers,"同音校对不应占掉复核结果或超时回执");
        assertEquals("",contrast.alternative(1,words),"开头音节分歧不替换主稿");
        assertEquals(2,model.brief.size());
    }

    @Test void pairedReactionsCannotConsumeCorrectionsNegativeWordsOrAnAddressAlone() {
        assertTrue(PendingQuestion.agree("我明白了。","我明白。"));
        assertTrue(PendingQuestion.agree("您是的。","您是的。"),"应答人称");
        assertTrue(PendingQuestion.agree("我对对。","我对对对。"),"重复应声");
        for (String s:List.of("我明白吗？","我明白？","我不明白。","你明白。","我明白了，但是怎么做？",
                "我等一下。","我没听懂。","我改到明天。","我不对。","我好的呢","我呢。","我看了。"))
            assertFalse(PendingQuestion.agree("我明白。",s),s);
        assertFalse(PendingQuestion.agree("你好吗","你好吗"));
        assertFalse(PendingQuestion.agree("我明白。",null));
    }

    private void awaitingQuestion() {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),true,false,true);
        model.fullReply="mō né";
        model.shortReply="您呐。";
        window.open(2,0,false,false,true);
        feed(18,950);
    }

    @Test void aPromptIsNotDeliveryAndItDoesNotDisableBriefEvidence() throws Exception {
        for (String mode:List.of("prompt","body","different","question")) {
            events.clear();
            model.brief.clear();
            model.full.clear();
            window=new RecognitionWindow(model,tasks,events::add,
                    new ConnectionHints(()->false,false,false,false,false),true,false,true);
            boolean eligible=mode.equals("prompt");
            model.fullReply=mode.equals("question")?"你听清了吗？":"我明白了。";
            model.shortReply=mode.equals("different")?"你听我说。":"我明白。";
            window.open(1,0,true,false,!mode.equals("body"));
            feed(18,950);
            deliver(1);
            if (events.isEmpty()) deliver(1);
            var main=events.getLast();
            assertEquals(model.fullReply,main.get("text"),mode);
            assertEquals(eligible,"address".equals(main.get("intent")),mode);
            // 原来的重叠短识别仍须执行，不能只为保留应声丢掉真插话的证据。
            model.shortReply="等一下。";
            feed(4,950);
            deliver(1);
            assertEquals("asr.hint",events.getLast().get("type"),mode);
            assertEquals("request",events.getLast().get("intent"),mode);
            window.reset();
        }
    }

    @Test void aShortAddressWhileWaitingPreservesTheTranscriptAndReusesOnlyIdenticalPcm() throws Exception {
        awaitingQuestion();
        deliver(2);
        assertEquals("address",events.getLast().get("intent"));
        assertEquals("mō né",events.getLast().get("text"));
        feed(3,0);
        window.request(2,420,true,true);
        assertEquals("address",events.getLast().get("intent"));
        assertEquals("asr.final",events.getLast().get("type"));
        assertEquals(1,model.full.size());
        assertEquals(1,model.brief.size());
        window.resume(2);
        model.fullReply="不对，我要听第二种办法。";
        feed(11,800);
        window.request(2,640,true,true);
        deliver(1);
        assertEquals("request",events.getLast().get("intent"));
        assertEquals(1,model.brief.size());
    }

    @Test void aLateShortReviewCannotOverrideNewSpeechOrANewOwner() throws Exception {
        model.waitShort=new CountDownLatch(1);
        awaitingQuestion();
        deliver(1);
        feed(4,820);
        window.end(2);
        window.open(3,440,false,false);
        model.waitShort.countDown();
        model.fullReply="请问还有别的办法吗？";
        feed(18,930);
        for (int i=0;i<3 && events.stream().noneMatch(e->"asr.partial".equals(e.get("type")));i++) deliver(1);
        assertEquals(3L,events.getLast().get("id"));
        assertTrue(events.stream().noneMatch(t->"address".equals(t.get("intent"))));
    }

    @Test void addressReviewCannotDiscardNewFactsOrAnUnclearQuestion() throws Exception {
        for (String s:List.of("","No.","Wait.","stop","不要。","好的。","明天三点","çà va ?","sáng nay?","più 3"))
            assertFalse(PendingQuestion.uncertain(s),s);
        for (String s:List.of("","嗯？","你说慢点。","不。","那怎么办","您呢？","买两个。","我没说完","No.","Xin chào."))
            assertFalse(PendingQuestion.address(s),s);
        assertFalse(PendingQuestion.address(null));
        awaitingQuestion();
        model.shortReply="等等。";
        deliver(2);
        assertEquals("unknown",events.getLast().get("intent"));
        assertEquals(model.fullReply,events.getLast().get("text"));
    }

    @Test void aFailedBriefRecognitionReturnsThePrimaryInsteadOfHoldingTheCall() throws Exception {
        awaitingQuestion();
        model.shortReply=null;
        deliver(2);
        assertEquals("unknown",events.getLast().get("intent"));
        assertEquals(model.fullReply,events.getLast().get("text"));
    }

    private void measurement(boolean fresh,boolean shortText,boolean weak,int gap) {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),shortText,fresh);
        model.fullReply=MEASURE;
        model.shortReply="5应该买多宽。";
        feed(8,500);
        feed(gap,0);
        feed(16,600);
        feed(2,0);
        window.open(1,0,weak,weak);
    }

    private void fadingTail() throws Exception {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),false,false,true);
        feed(24,1200);
        window.open(1,0,false,false);
        feed(16,1200);
        feed(1,840);
        feed(1,540);
        assertNull(callbacks.poll(30,TimeUnit.MILLISECONDS));
    }

    @Test void periodicRefreshCanWaitForAnIntactFallingTail() throws Exception {
        fadingTail();
        feed(1,180);
        feed(1,74);
        feed(1,0);
        deliver(1);
        assertEquals(List.of(44*AudioHistory.FRAME),model.full.stream().map(x->x.length).toList());
        assertEquals(900L,events.getFirst().get("through"));
        window.request(1,900,true,true);
        assertEquals(1,model.full.size());
    }

    @Test void fallingTailDoesNotBlockFinalOrAResumedVoice() throws Exception {
        fadingTail();
        window.request(1,840,true,true);
        deliver(1);
        assertEquals(42*AudioHistory.FRAME,model.full.getFirst().length);
        window.end(1);
        window.open(2,400,false,false);
        feed(16,1200);
        feed(1,720);
        feed(1,240);
        feed(1,500);
        deliver(1);
        assertEquals(1220L,events.getLast().get("through"));
    }

    private void fallingFrame() throws Exception {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),false,false,true);
        feed(32,1400);
        window.open(1,0,false,false);
        feed(10,900);
        byte[] pcm=new byte[AudioHistory.FRAME];
        for (int j=0;j<3*pcm.length/4;j+=2) pcm[j]=(byte)200;
        window.feed(pcm);
        deliver(1);
        assertEquals(List.of("asr.partial"),types());
        assertEquals(860L,events.getLast().get("through"));
    }

    private void decayingFrame(int ending) {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),false,false,true);
        feed(24,2200);
        window.open(1,0,false,false);
        feed(16,1800);
        byte[] pcm=new byte[AudioHistory.FRAME];
        for (int i=0;i<pcm.length;i+=2) {
            int value=i<3*pcm.length/4 ? 600 : ending;
            pcm[i]=(byte)value;
            pcm[i+1]=(byte)(value>>8);
        }
        window.feed(pcm);
    }

    @Test void loudHeadWithASharpFadeCanStartDecodingBeforeSilence() throws Exception {
        decayingFrame(44);
        deliver(1);
        assertEquals(List.of("asr.partial"),types());
        assertEquals(820L,events.getFirst().get("through"));
        assertEquals(41*AudioHistory.FRAME,model.full.getFirst().length);
        feed(1,8);
        window.request(1,840,true,true);
        assertEquals(List.of("asr.partial","asr.cached","asr.final"),types());
        assertEquals(1,model.full.size());
    }

    @Test void loudFadingFrameBeforeAWeakContinuationCannotShortenTheFinal() throws Exception {
        decayingFrame(66);
        deliver(1);
        feed(4,90);
        window.request(1,900,true,true);
        deliver(1);
        assertEquals(List.of("asr.partial","asr.decoding","asr.final"),types());
        assertEquals(2,model.full.size());
        assertEquals(45*AudioHistory.FRAME,model.full.getLast().length);
    }

    @Test void tailStillAtVoiceLevelNeedsTheNextFrame() throws Exception {
        decayingFrame(120);
        feed(1,0);
        deliver(1);
        assertEquals(840L,events.getFirst().get("through"));
        assertEquals(41*AudioHistory.FRAME,model.full.getFirst().length);
    }

    @Test void quietFramesAfterDecayCanReuseTheCompleteAudio() throws Exception {
        fallingFrame();
        feed(7,0);
        window.request(1,1000,true,true);
        assertEquals(List.of("asr.partial","asr.cached","asr.final"),types());
        assertEquals(1,model.full.size());
        assertEquals(43*AudioHistory.FRAME,model.full.getFirst().length);
    }

    @Test void softConsonantsAfterDecayStillRequireACompleteFinal() throws Exception {
        fallingFrame();
        feed(2,80);
        window.request(1,900,true,true);
        deliver(1);
        assertEquals("asr.final",events.getLast().get("type"));
        assertEquals(2,model.full.size());
        assertEquals(45*AudioHistory.FRAME,model.full.getLast().length);
    }

    @Test void periodicRefreshCannotBeDeferredMoreThanFourFrames() throws Exception {
        fadingTail();
        for (int energy:new int[]{340,220,136,90}) feed(1,energy);
        deliver(1);
        assertEquals(920L,events.getFirst().get("through"));
    }

    @Test void dailyTailCheckReconcilesDimensionsWithoutEnablingRecognitionReplacement() throws Exception {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),true,false,true);
        model.fullReply="这块板的长度是两米，最应该买多长？";
        model.shortReply="七，应该买多长。";
        feed(8,500);
        feed(25,0);
        feed(16,600);
        feed(2,0);
        window.open(1,0,false,false);
        window.request(1,1020,true,true);
        deliver(1);
        if (events.size()==1) deliver(1);
        assertEquals(List.of("asr.decoding","asr.final"),types());
        assertEquals(model.fullReply,events.getLast().get("text"));
        assertEquals(true,events.getLast().get("measurement_conflict"));
        assertEquals(1,model.brief.size());
        assertEquals(1,model.full.size());
    }

    @Test void onlyTheFinalCanReportAConflictAndTheTranscriptIsNeverRewritten() throws Exception {
        measurement(true,true,false,21);
        window.request(1,940,false,true);
        deliver(1);
        assertTrue(model.brief.isEmpty());
        assertFalse(events.get(0).containsKey("measurement_conflict"));
        window.request(1,940,true,true);
        window.request(1,940,true,true);
        deliver(1);
        assertEquals(List.of("asr.partial","asr.cached","asr.final"),types());
        var result=events.get(2);
        assertEquals(MEASURE,result.get("text"));
        assertEquals(true,result.get("measurement_conflict"));
        assertEquals(940L,result.get("through"));
        assertEquals(1,model.full.size());
        assertEquals(1,model.brief.size());
        assertEquals(24*AudioHistory.FRAME,model.brief.get(0).length);
    }

    @Test void directFinalRunsTheSameCheckWhenItUpgradesAnInFlightDecode() throws Exception {
        measurement(true,true,false,21);
        window.request(1,900,false,true);
        window.request(1,940,true,true);
        deliver(2);
        assertEquals(List.of("asr.final"),types());
        assertEquals(true,events.get(0).get("measurement_conflict"));
        assertEquals(MEASURE,events.get(0).get("text"));
    }

    @Test void missingEvidenceAndDisabledOrWeakInputsDoNotOccupyTheShortRecognizer() throws Exception {
        for (String condition:List.of("off","short-off","weak","ordinary","no-pause")) {
            int gap=condition.equals("no-pause")?20:21;
            measurement(!condition.equals("off"),!condition.equals("short-off"),condition.equals("weak"),gap);
            if (condition.equals("ordinary")) model.fullReply="周末去公园要带什么？";
            window.request(1,(26+gap)*20,true,true);
            deliver(1);
            assertEquals(List.of("asr.decoding","asr.final"),types(),condition);
            assertFalse(events.get(1).containsKey("measurement_conflict"));
            assertTrue(model.brief.isEmpty());
            events.clear();
        }
    }

    @Test void disagreementAboutOtherWordsOrFailedShortRecognitionLeavesTheMainResultIntact() throws Exception {
        for (String tail:new String[]{"应该买多宽。","5个箱子怎么摆？","",null}) {
            measurement(true,true,false,21);
            model.shortReply=tail;
            window.request(1,940,true,true);
            deliver(2);
            assertEquals(List.of("asr.decoding","asr.final"),types());
            assertFalse(events.get(1).containsKey("measurement_conflict"));
            assertEquals(MEASURE,events.get(1).get("text"));
            events.clear();
        }
    }

    @Test void aBusyHintChannelDoesNotQueueAnotherShortRequestOrDelayTheCachedFinal() throws Exception {
        measurement(true,true,false,21);
        window.open(2,0,true,false);
        window.request(2,940,false,true);
        deliver(1);
        feed(1,0);
        // 已触发重叠短段提示但事件循环尚未处理回调，此时不排队抢占短段识别。
        window.request(2,960,true,true);
        assertEquals(List.of("asr.partial","asr.cached","asr.final"),types());
        assertFalse(events.get(2).containsKey("measurement_conflict"));
        assertEquals(MEASURE,events.get(2).get("text"));
        deliver(1);
        assertEquals(1,model.brief.size());
        assertEquals(3,events.size());
    }

    @Test void aStalledCheckFallsBackEvenWithoutAnotherFrameAndCannotPublishTwice() throws Exception {
        measurement(true,true,false,21);
        model.waitShort=new CountDownLatch(1);
        try {
            window.request(1,940,true,true);
            deliver(1);
            var timeout=callbacks.poll(1500,TimeUnit.MILLISECONDS);
            assertNotNull(timeout);
            timeout.run();
            assertEquals(List.of("asr.decoding","asr.final"),types());
            assertEquals(MEASURE,events.get(1).get("text"));
            assertFalse(events.get(1).containsKey("measurement_conflict"));
        } finally { model.waitShort.countDown(); }
        tasks.brief(()->true,(done,error)->assertTrue(done));
        deliver(1);
        assertTrue(callbacks.isEmpty());
        assertEquals(List.of("asr.decoding","asr.final"),types());
    }

    @Test void resumedAndRetiredWindowsIgnoreEvenAnAlreadyPostedMeasurement() throws Exception {
        for (boolean resume:new boolean[]{true,false}) {
            measurement(true,true,false,21);
            window.request(1,940,true,true);
            deliver(1);
            var old=callbacks.poll(2,TimeUnit.SECONDS);
            assertNotNull(old);
            if (resume) window.resume(1);
            else { window.end(1); window.open(2,0,false,false); }
            old.run();
            assertFalse(types().contains("asr.final"));
            events.clear();
        }
    }

    @Test void finalUpgradesMatchingInFlightPartialWithoutASecondDecode() throws Exception {
        feed(5, 500);
        window.open(1, 0, false, false);
        window.request(1, 100, false, true);
        feed(3, 0);
        window.request(1, 160, true, true);
        window.request(1, 160, true, true);
        deliver(1);
        assertEquals(List.of("asr.final"), types());
        assertEquals(160L, events.get(0).get("through"));
        assertEquals("主稿5", events.get(0).get("text"));
        assertEquals(1, model.full.size());
    }

    @Test void cachedFinalAdvancesRevisionAndCannotReadBeyondItsCut() throws Exception {
        feed(4, 500);
        feed(1, 0);
        feed(1, 800);
        window.open(1, 20, false, false);
        window.request(1, 80, false, false);
        deliver(1);
        window.request(1, 100, true, true);
        window.request(1, 120, false, true);
        assertEquals(List.of("asr.partial", "asr.cached", "asr.final"), types());
        assertEquals(1, model.full.size());
        assertEquals("主稿3", events.get(2).get("text"));
        assertEquals(100L, events.get(2).get("through"));
        assertEquals(2L, events.get(2).get("revision"));
    }

    @Test void changedFinalSupersedesBothInFlightAndQueuedPartials() throws Exception {
        feed(6, 500);
        window.open(1, 0, false, false);
        window.request(1, 40, false, true);
        window.request(1, 60, false, true);
        window.request(1, 100, false, true);
        window.request(1, 120, true, true);
        deliver(2);
        assertEquals(List.of("asr.decoding", "asr.final"), types());
        assertEquals("主稿6", events.get(1).get("text"));
        assertEquals(2, model.full.size());
    }

    private void enableTailCheck() {
        window=new RecognitionWindow(model,tasks,events::add,
                new ConnectionHints(()->false,false,false,false,false),false,true);
    }

    @Test void firstQuietFrameBelowTheNearSpeechThresholdIsRevocable() throws Exception {
        enableTailCheck();
        feed(4,500);
        window.open(1,0,false,false);
        window.request(1,80,false,false);
        feed(1,114);
        window.request(1,100,false,true);
        feed(3,115);
        deliver(1);
        assertEquals(List.of("asr.superseded","asr.partial"),types());
        assertEquals(100L,events.get(0).get("through"));
        window.request(1,160,true,true);
        deliver(1);
        assertEquals("主稿8",events.get(3).get("text"));
        assertEquals("asr.final",events.get(3).get("type"));
    }

    @Test void aLoudFrameOrWeakWindowCannotBecomeACancellableQuietCheck() throws Exception {
        enableTailCheck();
        for (boolean weak:new boolean[]{false,true}) {
            long start=weak?160:0;
            feed(4,500);
            long owner=weak?2:1;
            window.open(owner,start,weak,weak);
            window.request(owner,start+80,false,false);
            feed(1,weak?50:115);
            window.request(owner,start+100,false,true);
            feed(3,500);
            deliver(2);
            assertEquals(List.of("asr.partial","asr.partial"),types());
            events.clear();
        }
    }

    @Test void explicitCheckDoesNotRepeatTheSamePeriodicCoverageAlreadyBeingDecoded() throws Exception {
        enableTailCheck();
        window.open(1,0,false,false);
        feed(17,500);
        feed(1,50);
        window.request(1,360,false,true);
        deliver(1);
        assertEquals(List.of("asr.partial"),types());
        assertEquals(1,model.full.size());
        window.request(1,360,true,true);
        assertEquals(List.of("asr.partial","asr.cached","asr.final"),types());
    }

    @Test void speechResumingDuringBusyDecoderDropsOnlyTheStalePauseCheck() throws Exception {
        enableTailCheck();
        feed(4,500);
        window.open(1,0,false,false);
        window.request(1,80,false,false);
        feed(2,500);
        feed(2,0);
        window.request(1,160,false,true);
        feed(3,500);
        deliver(1);
        assertEquals(List.of("asr.superseded","asr.partial"),types());
        assertEquals(160L,events.get(0).get("through"));
        feed(1,0);
        window.request(1,240,true,true);
        deliver(1);
        assertEquals(2,model.full.size());
        assertEquals("主稿11",events.get(events.size()-1).get("text"));
        assertEquals("asr.final",types().get(types().size()-1));
    }

    @Test void periodicRefreshSurvivesAQuietCheckWithIdenticalCoverage() throws Exception {
        enableTailCheck();
        window.open(1,0,false,false);
        feed(18,500);
        deliver(1);
        feed(33,500);
        feed(3,0);
        // 720 毫秒的推理还未回调，1080 毫秒时周期刷新先入队，首问复核覆盖同一帧。
        window.request(1,1080,false,true);
        feed(3,500);
        deliver(2);
        assertEquals(List.of(360L,720L,1080L),events.stream().map(e->e.get("through")).toList());
        assertFalse(types().contains("asr.superseded"));
        window.request(1,1140,true,true);
        deliver(1);
        assertEquals("asr.final",types().get(types().size()-1));
        assertEquals(1140L,events.get(events.size()-1).get("through"));
    }

    @Test void isolatedNoiseAndPeriodicRecognitionCannotCancelAQueuedCheck() throws Exception {
        enableTailCheck();
        feed(4,500);
        window.open(1,0,false,false);
        window.request(1,80,false,false);
        feed(2,500);
        feed(2,0);
        window.request(1,160,false,true);
        feed(2,500);
        feed(1,0);
        feed(2,500);
        deliver(2);
        assertEquals(List.of("asr.partial","asr.partial"),types());
        assertEquals(160L,events.get(1).get("through"));
        window.request(1,260,false,false);
        feed(1,500);
        feed(1,0);
        window.request(1,300,false,false);
        feed(4,500);
        deliver(2);
        assertEquals(4,model.full.size());
        assertFalse(types().contains("asr.superseded"));
    }

    @Test void coalescesWaitingPartialsIntoTheLatestWindow() throws Exception {
        feed(5, 500);
        window.open(1, 0, false, false);
        for (long end = 20; end <= 100; end += 20) window.request(1, end, false, false);
        deliver(2);
        assertEquals(List.of("asr.partial", "asr.partial"), types());
        assertEquals("主稿1", events.get(0).get("text"));
        assertEquals("主稿5", events.get(1).get("text"));
        assertEquals(2, model.full.size());
    }

    @Test void resumeWithdrawsPendingFinalAndReadsUpToCurrentAudio() throws Exception {
        feed(4, 500);
        window.open(1, 0, false, false);
        window.request(1, 80, true, true);
        feed(3, 500);
        window.resume(1);
        deliver(2);
        assertEquals(List.of("asr.decoding", "asr.partial"), types());
        assertEquals("主稿7", events.get(1).get("text"));
        assertEquals(140L, events.get(1).get("through"));
    }

    @Test void newOwnerDiscardsOldModelCallbackAndNeverReusesPreviousOwnersCache() throws Exception {
        feed(6, 500);
        window.open(1, 0, false, false);
        window.request(1, 40, false, false);
        deliver(1);
        window.request(1, 80, false, false);
        window.open(2, 80, false, false);
        window.request(1, 120, true, true);
        window.resume(1);
        window.request(2, 120, true, true);
        deliver(2);
        assertEquals(List.of("asr.partial", "asr.decoding", "asr.final"), types());
        assertEquals(2L, events.get(2).get("id"));
        assertEquals("主稿2", events.get(2).get("text"));
        assertEquals(3, model.full.size());
    }

    @Test void silentAndFailedFinalsAreExplicitAndFailureDoesNotPoisonNextRead() throws Exception {
        feed(1, 0);
        window.open(1, 0, false, false);
        window.request(1, 20, true, true);
        assertEquals(List.of("asr.cached", "asr.final"), types());
        assertEquals("", events.get(1).get("text"));
        assertTrue(model.full.isEmpty());
        feed(2, 500);
        window.open(2, 20, false, false);
        model.failNext = true;
        window.request(2, 60, true, true);
        deliver(1);
        assertEquals(List.of("asr.decoding", "asr.failed", "asr.final"), types().subList(2, 5));
        assertEquals("", events.get(4).get("text"));
        window.resume(2);
        deliver(1);
        assertEquals("主稿2", events.get(5).get("text"));
    }

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    void openingNounMovesTheSecondShortWindowWithoutAnotherRecognition() throws Exception {
        for (String line:List.of("我跟。","您呢。","我问。","你不。","我好。","我这。","你要。","你家？","No."))
            assertFalse(com.remond.speechgateway.provider.atd.policy.ReplyPolicy.reviewOpening(line),line);
        String flag="mjsip.atd.bargeGuard";
        String original=System.getProperty(flag);
        try {
            for (String kind:List.of("word","social","unguarded","off")) {
                System.setProperty(flag,Boolean.toString(!kind.equals("unguarded")));
                window=new RecognitionWindow(model,tasks,events::add,
                        new ConnectionHints(()->false,false,false,false,false),true,false,!kind.equals("off"));
                model.shortReply="social".equals(kind) ? "你说。" : "我班。";
                model.brief.clear();
                model.full.clear();
                window.open(1,0,true,false);
                feed(22,900);
                deliver(2);
                feed(4,900);
                boolean moved=kind.equals("word");
                if (moved) deliver(1);
                feed(5,900);
                if (!moved) deliver(1);
                assertEquals(2,model.brief.size(),kind);
                assertEquals((moved?26:31)*AudioHistory.FRAME,model.brief.getLast().length,kind);
                assertEquals(1,model.full.size());
                window.reset();
            }
        } finally {
            if (original==null) System.clearProperty(flag);
            else System.setProperty(flag,original);
        }
    }

    @Test void weakOverlapStartsEarlyAndPublishesIntentWithoutReplacingFullText() throws Exception {
        window.open(1, 0, true, true);
        feed(17, 50);
        assertTrue(events.isEmpty());
        feed(1, 50);
        deliver(2);
        assertEquals(1, model.brief.size());
        assertEquals(1, model.full.size());
        Map<String, Object> hint = events.stream().filter(e -> "asr.hint".equals(e.get("type")))
                .findFirst().orElseThrow();
        assertEquals(360L, hint.get("through"));
        assertEquals("request", hint.get("intent"));
        assertEquals("", hint.get("text"));
        assertTrue(events.stream().anyMatch(e -> "主稿18".equals(e.get("text"))));
    }

    @Test void lateShortAndFullResultsCannotReachTheNextOwner() throws Exception {
        window.open(1, 0, true, false);
        feed(22, 500);
        window.open(2, 440, false, false);
        deliver(2);
        assertTrue(events.isEmpty());
        assertEquals(1, model.brief.size());
        assertEquals(1, model.full.size());
    }

    @Test void sameOwnerResumeCannotReviveAnEarlierShortHint() throws Exception {
        window.open(1, 0, true, true);
        feed(18, 50);
        window.request(1, 360, true, true);
        feed(2, 50);
        window.resume(1);
        // 短段、旧主稿和续说主稿都在恢复后才投递，先后顺序不影响结果。
        deliver(3);
        assertEquals(1, model.brief.size());
        assertEquals(List.of("asr.partial"), types());
        assertEquals("主稿20", events.get(0).get("text"));
        feed(6, 50);
        deliver(1);
        assertEquals(List.of("asr.partial", "asr.hint"), types());
        assertEquals(520L, events.get(1).get("through"));
    }

    @Test void invalidCutsCannotReplaceQueuedPartialOrFreezeWindowAsFinal() throws Exception {
        feed(5, 500);
        window.open(1, 20, false, false);
        window.request(1, 40, false, false);
        window.request(1, 60, false, false);
        assertThrows(IllegalArgumentException.class, () -> window.request(1, -1, true, true));
        assertThrows(IllegalArgumentException.class, () -> window.request(1, 41, false, true));
        assertThrows(IllegalArgumentException.class, () -> window.request(1, 120, true, true));
        deliver(2);
        assertEquals(List.of("asr.partial", "asr.partial"), types());
        assertEquals(60L, events.get(1).get("through"));
        window.request(1, 100, true, true);
        deliver(1);
        assertEquals("asr.final", events.get(3).get("type"));
        assertEquals("主稿4", events.get(3).get("text"));
    }

    @Test void invalidOpenOrOverlongWindowNeverStartsRecognition() {
        feed(4500, 0);
        for (long start : new long[]{-20, 1, 90_020})
            assertThrows(IllegalArgumentException.class, () -> window.open(1, start, false, false));
        window.open(1, 0, false, false);
        assertThrows(IllegalArgumentException.class, () -> window.open(1, 20, false, false));
        feed(1, 500);
        assertThrows(IllegalArgumentException.class, () -> window.open(2, 0, false, false));
        window.request(1, 90_020, true, true);
        assertEquals(List.of("error"), types());
        assertTrue(model.full.isEmpty());
    }

    @Test void saturatedDeviceDoesNotLeaveAnUncancellableRequest() {
        feed(5, 500);
        window.open(1, 0, false, false);
        for (int i=0; i<9; i++)
            tasks.schedule(InferenceScheduler.Stage.PARTIAL, ()->1, (n,e)->{});
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                ()->window.request(1,100,true,true));
        assertDoesNotThrow(window::reset);
    }

    @Test void closedWindowNeverRefreshesOrPublishesLateText() throws Exception {
        feed(5,500);
        window.open(1,0,false,false);
        window.request(1,100,false,true);
        window.end(1);
        deliver(1);
        feed(30,500);
        assertTrue(events.isEmpty());
        assertEquals(1,model.full.size());
    }
}
