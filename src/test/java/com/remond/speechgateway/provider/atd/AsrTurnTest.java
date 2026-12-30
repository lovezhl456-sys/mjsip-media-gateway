package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AsrTurnTest extends OverlapCallFixture {
    private static final String FIRST="文档需要怎样分类？";
    private long rev,finalAt=-1;
    private int requested;
    private AtdTurns turns;

    @Override public boolean quietSince(long at) { return now>at; }
    @Override public long ordinaryVersion(String text) { return 8; }
    @Override public void waitForUser() { events.add("wait"); }
    @Override public void recognize(long epoch,long end,boolean terminal) {
        if (terminal) { finalAt=end;requested++; }
    }
    @Override public void resumeRecognition(long id) { events.add("resume"); }
    @Override public void prepare(long id,String text) { events.add("prepare"); }
    @Override public void discard(long id) { events.add("discard"); }

    void setup(TurnMode mode,boolean playing) {
        speaking=playing;
        turns=new AtdTurns(this,true,true,true,true,true,
                new AtdTurns.FollowUp(false,false,true,true,false,true),
                new QuestionTiming(true,true,true),mode);
    }
    void feed(long end,boolean voice) {
        while (now<end) {
            now+=20;
            if (voice) turns.voice(now);
            else { turns.quietFrame(0);turns.quietFirst(now); }
            turns.inputFrame(now,voice?850:0);
            turns.deferPlayback(now,speaking);
        }
    }
    void phrase(String text,String hint) {
        long at=now+1000;
        feed(at,true);
        feed(at+100,false);
        turns.result(owner,++rev,now,text,false,hint);
        feed(at+480,false);
        turns.result(owner,++rev,now,text,false,hint);
    }
    void finish(String text,String hint) {
        assertTrue(finalAt>0,events.toString());
        turns.result(owner,++rev,finalAt,text,true,hint);
    }
    void count(String name,int wanted) {
        assertEquals(wanted,Collections.frequency(events,name),events.toString());
    }

    @Test void processNextQuestionEvenWithoutAnyDetectorMessages() {
        setup(TurnMode.ASR,false);
        phrase(FIRST,"unknown");
        feed(2260,false);
        assertEquals(0,requested);
        feed(2280,false);
        assertEquals(2280,finalAt,events.toString());
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        count("commit",1);
        long original=owner;
        expectedReply="那混合的呢？";
        phrase(expectedReply,"unknown");
        assertNotEquals(original,owner);
        feed(6400,false);
        turns.result(original,++rev,finalAt,FIRST,true,"unknown");
        finish(expectedReply,"unknown");
        count("commit",2);
        count("stale_asr",1);
        count("asr_end_stable",1);
        count("asr_end_safe",1);
        assertEquals(2,requested);
    }

    @Test void strictControlRemainsAvailable() {
        setup(TurnMode.REQUIRED,false);
        phrase(FIRST,"unknown");
        feed(5200,false);
        assertEquals(0,requested);
        count("commit",0);
    }

    private final com.remond.speechgateway.provider.atd.control.DetectorEvents detector=
            new com.remond.speechgateway.provider.atd.control.DetectorEvents();

    private void modelTick(int at,String label) {
        feed(at,false);
        var input=new ObjectMapper().createObjectNode().put("type","tick").put("token",label)
                .put("playing",false).put("k",at/320-1).put("end_ms",at);
        turns.tick(detector.accept(input,turns.consumedThrough()));
    }

    @Test void delayedCloseOfAnAlreadyAnsweredQuestionCannotOpenAnEmptyWindow() {
        setup(TurnMode.DUAL,false);
        phrase(FIRST,"unknown");
        for (int at=320;at<=2240;at+=320) modelTick(at,at==960?"speak":"silent");
        feed(2300,false);
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        count("commit",1);
        long first=owner;
        modelTick(2560,"turn_end");
        assertEquals(first,owner,events.toString());
        assertEquals(1,requested);
        modelTick(2880,"taken");
        assertNotEquals(first,owner,"新发声可由检测器独立开轮");
    }

    @Test void newVoiceDuringPendingLossMustResumeEvenInsideOldTolerance() {
        setup(TurnMode.DUAL,false);
        feed(1000,true);
        feed(1220,false);
        turns.result(owner,++rev,1220,"我要了解这个规定。",false,"unknown");
        feed(1240,false);
        for (int at=320;at<=960;at+=320) tick(turns,at,"silent");
        tick(turns,1280,"turn_end","turn_start","turn_end");
        assertEquals(1280,finalAt);
        turns.detectorLost();
        feed(1340,true);
        finish("我要了解这个规定。","unknown");
        count("resume",1);
        count("stale_final",1);
        count("commit",0);
    }

    @Test void partialResultsNeedNotBeAvailableForIndependentFinalRecognition() {
        setup(TurnMode.ASR,false);
        feed(1200,true);
        feed(3140,false);
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        count("commit",1);
        assertEquals(1,requested);
    }

    @Test void silenceLabelsCannotExpireARealWindowBeforeSlowRecognitionCanFinish() {
        setup(TurnMode.DUAL,false);
        feed(1000,true);
        for (int at=320;at<=2880;at+=320) modelTick(at,"silent");
        feed(3100,false);
        assertEquals(1,requested,events.toString());
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        count("commit",1);
    }

    @Test void silenceLabelsCannotEraseUnconfirmedFollowUpDuringPlayback() {
        setup(TurnMode.DUAL,true);
        expectedReply="再详细说说手头资料如何整理？";
        phrase(expectedReply,"unknown");
        for (int at=320;at<=2880;at+=320) modelTick(at,"silent");
        feed(3100,false);
        assertEquals(1,requested,events.toString());
        finish(expectedReply,"unknown");
        count("commit",1);
        assertFalse(speaking);
    }

    @Test void independentCompletionSurvivesDetectorPhaseAndCallbackReordering() {
        // 参数刻意覆盖 20 毫秒输入帧与 320 毫秒判轮拍的全部相位。以提交次数和代次为断言。
        for (int offset=0;offset<320;offset+=20) {
            for (int lag:new int[]{0,60,260,480,1080}) {
                for (int delay:new int[]{0,80,340}) {
                    var scenario=new AsrTurnTest();
                    scenario.arbitrate(offset,lag,delay);
                }
            }
        }
    }

    private void arbitrate(int offset,int lag,int delay) {
        setup(TurnMode.DUAL,false);
        expectedReply="户外摄影需要怎样整理器材？";
        int end=1100+offset;
        int packet=320;
        boolean complete=false;
        for(int t=20;t<=5200;t+=20) {
            feed(t,t<=end);
            if (t==end+80 || t==end+440 || t==end+800)
                turns.result(owner,++rev,t,expectedReply,false,"unknown");
            if (t>=packet+lag) {
                modelTick(packet,packet==640 ? "taken":packet==2240 ? "turn_end":"silent");
                packet+=320;
            }
            if (!complete && finalAt>0 && t>=finalAt+delay) {
                finish(expectedReply,"unknown");
                complete=true;
            }
        }
        assertTrue(complete,events.toString());
        assertEquals(1,requested,events.toString());
        count("commit",1);
    }

    @Test void detectorCanBeFirstWithoutWaitingForAnyPartial() {
        setup(TurnMode.DUAL,false);
        feed(1000,true);
        for(int at=320;at<=960;at+=320) modelTick(at,"taken");
        modelTick(1280,"eager");
        modelTick(1600,"turn_end");
        assertEquals(1600,finalAt);
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        feed(5000,false);
        count("commit",1);
        assertEquals(1,requested);
        count("asr_end_safe",0);
    }

    @Test void atdAndAsrCannotFinalizeTwice() {
        setup(TurnMode.DUAL,false);
        phrase(FIRST,"unknown");
        for(int end=320;end<=2240;end+=320) {
            feed(end,false);
            tick(turns,end,"silent");
        }
        feed(2300,false);
        assertEquals(1,requested);
        tick(turns,2560,"turn_end","turn_start","turn_end");
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        finish(FIRST,"unknown");
        feed(5500,false);
        count("commit",1);
        assertEquals(1,requested);
    }

    @Test void keepPendingDecisionWhenLosingDetector() {
        setup(TurnMode.DUAL,false);
        phrase(FIRST,"unknown");
        for(int end=320;end<=1280;end+=320) tick(turns,end,"silent");
        feed(1600,false);
        var frame=new ObjectMapper().createObjectNode().put("end_ms",1600).put("token","turn_end").put("p_eot",0.2);
        frame.putArray("events").addObject().put("type","turn_end");
        turns.tick(frame);
        assertEquals(1600,finalAt);
        turns.detectorLost();
        expectedReply=FIRST;
        finish(FIRST,"unknown");
        count("commit",0);
        feed(2600,false);
        count("commit",1);
        count("eot_release",1);
        assertEquals(1,requested);
    }

    @Test void resumedSpeechRevokesPriorFinalRequestAndLateResult() {
        setup(TurnMode.ASR,false);
        phrase(FIRST,"unknown");
        feed(2320,false);
        assertTrue(finalAt>0);
        feed(2420,true);
        finish(FIRST,"unknown");
        count("stale_final",1);
        count("commit",0);
        expectedReply="改一下，问的是怎样备份。";
        phrase(expectedReply,"unknown");
        feed(6500,false);
        finish(expectedReply,"unknown");
        count("commit",1);
        count("resume",1);
    }

    @Test void interruptAndReplace() {
        setup(TurnMode.ASR,true);
        expectedReply="请重新解释一下这个步骤。";
        phrase(expectedReply,"request");
        feed(3800,false);
        finish(expectedReply,"request");
        assertFalse(speaking);
        count("commit",1);
    }

    @Test void pauseIsNotAModelRequest() {
        setup(TurnMode.ASR,true);
        phrase("等一下","request");
        feed(3800,false);
        finish("等一下","request");
        assertFalse(speaking);
        count("wait",1);
        count("commit",0);
    }

    @Test void silenceCannotGrantSpeakingRightsForAnAmbiguousReaction() {
        for (TurnMode mode:new TurnMode[]{TurnMode.ASR,TurnMode.DUAL}) {
            for (int duration:new int[]{180,460,800}) {
                var call=new AsrTurnTest();
                call.setup(mode,true);
                call.expectedReply="那个声音。";
                call.feed(duration,true);
                if (mode==TurnMode.DUAL) call.modelTick(320,"speak");
                call.feed(920,false);
                call.turns.result(call.owner,++call.rev,call.now,call.expectedReply,false,"unknown");
                call.feed(1240,false);
                call.turns.result(call.owner,++call.rev,call.now,call.expectedReply,false,"unknown");
                call.feed(3720,false);
                call.finish(call.expectedReply,"unknown");
                assertTrue(call.speaking,call.events.toString());
                call.count("commit",0);
                call.count("window_end",1);
            }
        }
    }

    @Test void priorReplyEndingWhileReviewingDoesNotTurnReactionIntoRequest() {
        setup(TurnMode.DUAL,true);
        expectedReply="那边。";
        feed(520,true);
        feed(2640,false);
        speaking=false;
        finish(expectedReply,"unknown");
        count("commit",0);
        count("window_end",1);
    }

    @Test void softQuestionCanTakeOverAtFinalEvenIfEarlierWordsWereUnclear() {
        for (TurnMode mode:new TurnMode[]{TurnMode.ASR,TurnMode.DUAL}) {
            var call=new AsrTurnTest();
            call.setup(mode,true);
            call.expectedReply="多久能到？";
            call.feed(420,true);
            call.feed(900,false);
            call.turns.result(call.owner,++call.rev,call.now,"那边。",false,"unknown");
            call.feed(3200,false);
            assertTrue(call.speaking,call.events.toString());
            call.finish(call.expectedReply,"unknown");
            call.count("commit",1);
            assertFalse(call.speaking);
        }
    }

    @Test void gapAndDuplicateNotificationsAreNotAccumulatedAsSpeech() {
        setup(TurnMode.ASR,true);
        expectedReply="这边。";
        for (int at=20;at<=1540;at+=20) {
            boolean voiced=at<=320 || at>1240;
            feed(at,voiced);
            if (voiced) turns.voice(at);
        }
        feed(4200,false);
        finish(expectedReply,"unknown");
        count("asr_no_takeover",1);
        assertTrue(speaking);
        count("commit",0);
    }

    @Test void askingToChangeThePlanStillPreemptsImmediately() {
        setup(TurnMode.ASR,true);
        expectedReply="改成后天出发。";
        feed(320,true);
        turns.result(owner,++rev,now,expectedReply,false,"unknown");
        assertFalse(speaking,events.toString());
        feed(3000,false);
        finish(expectedReply,"unknown");
        count("commit",1);
    }

    @Test void longStatementAndShortCorroboratedConditionStillGetAnAnswer() {
        for (boolean longForm:new boolean[]{false,true}) {
            var call=new AsrTurnTest();
            call.setup(TurnMode.ASR,true);
            call.expectedReply=longForm ? "我要在周日的下午出发。" : "周日出发。";
            int end=longForm ? 1540:720;
            call.feed(end,true);
            if (!longForm) call.turns.shortHint(call.owner,"unknown",end,call.expectedReply);
            call.feed(end+2600,false);
            call.finish(call.expectedReply,"unknown");
            call.count("commit",1);
            assertFalse(call.speaking);
        }
    }

    @Test void acknowledgementDoesNotTakeTheFloor() {
        setup(TurnMode.ASR,true);
        phrase("嗯嗯","ack");
        feed(3800,false);
        finish("嗯嗯","ack");
        assertTrue(speaking);
        count("commit",0);
    }
}
