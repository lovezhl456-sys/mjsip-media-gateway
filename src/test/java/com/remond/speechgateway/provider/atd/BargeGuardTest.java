package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.junit.jupiter.api.Assertions.*;

/** 固定上行 PCM、识别覆盖和 ATD 回调，仅切换可逆暂停策略。结果按输入时钟计，不含在途 RTP。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BargeGuardTest implements AtdTurns.Sink {
    private static final String FLAG="mjsip.atd.bargeGuard";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int ORIGIN=100;
    private record Outcome(int paused,int resumed,int cleared) {}
    private long owner;
    private int time, paused, resumed, cleared;

    @Override public long inputTime() { return time; }
    @Override public boolean replying() { return cleared<0; }
    @Override public boolean audible() { return replying(); }
    @Override public boolean interruptReply(String why) {
        assertEquals(-1,cleared);
        cleared=time-ORIGIN;
        return true;
    }
    @Override public void listen(long epoch,long from) { owner=epoch; }
    @Override public void recognize(long epoch,long end,boolean terminal) { fail("额外识别"); }
    @Override public void resumeRecognition(long epoch) { fail("意外重开"); }
    @Override public void prepare(long epoch,String text) { fail("意外草稿"); }
    @Override public void discard(long epoch) { fail("意外撤销"); }
    @Override public void commit(long epoch,String text,boolean reuse) { fail("意外提交"); }
    @Override public void waitForUser() { fail("意外等待"); }
    @Override public void trace(String kind,long at) {
        if (kind.equals("playback_paused")) { assertEquals(-1,paused); paused=time-ORIGIN; }
        if (kind.equals("playback_resumed")) { assertEquals(-1,resumed); resumed=time-ORIGIN; }
    }

    private AtdTurns newTurns(boolean guard,boolean responsive) {
        String previous=System.setProperty(FLAG,Boolean.toString(guard));
        try {
            return new AtdTurns(this,false,false,true,true,true,
                    new AtdTurns.FollowUp(false,false,false,false,false,responsive));
        } finally {
            if (previous==null) System.clearProperty(FLAG); else System.setProperty(FLAG,previous);
        }
    }

    private void tick(AtdTurns turns,int end,String token) {
        var frame=JSON.createObjectNode().put("token",token).put("end_ms",end);
        var events=frame.putArray("events");
        if (token.equals("taken")) events.addObject().put("type","turn_start").put("start_ms",ORIGIN);
        turns.tick(frame);
    }

    private static byte[] pcm(int frame) {
        var bytes=new byte[640];
        for (int i=0;i<320;i++) {
            int sample=(int)(3200*Math.sin(.08*(frame*320+i)));
            bytes[i*2]=(byte)sample;
            bytes[i*2+1]=(byte)(sample>>8);
        }
        return bytes;
    }

    private Outcome run(boolean guard,int voicedMs,String brief,String main,String first,String last) {
        return run(guard,true,voicedMs,brief,main,first,last);
    }

    private Outcome run(boolean guard,boolean responsive,int voicedMs,String brief,String main,String first,String last) {
        return run(guard,responsive,voicedMs,brief,main,first,last,320);
    }

    private Outcome run(boolean guard,boolean responsive,int voicedMs,String brief,String main,String first,String last,int arrival) {
        time=0;
        owner=0;
        paused=resumed=cleared=-1;
        var turns=newTurns(guard,responsive);
        var vad=new NearSpeech();
        for (int at=20;at<=1100;at+=20) {
            time=at+ORIGIN;
            byte[] input=at<=voicedMs ? pcm(at/20) : new byte[640];
            if (vad.voiced(input,time,false) && vad.sustained()) turns.voice(time);
            if (at==260) tick(turns,320,first);
            if (at==arrival && !brief.isEmpty()) turns.shortHint(owner,ReplyPolicy.intent(brief),ORIGIN+280,brief);
            if (at==540 && !main.isEmpty()) turns.result(owner,1,ORIGIN+420,main,false,
                    last.equals("echo") ? "echo" : ReplyPolicy.intent(main));
            if (at==580) tick(turns,640,voicedMs>580 ? "speak" : "silent");
            if (at==900) tick(turns,960,last.equals("echo") ? "silent" : last);
            boolean blocked=turns.deferPlayback(time,true);
            assertEquals(paused>=0 && resumed<0 && cleared<0,blocked,"送帧和事件不一致 "+at);
        }
        return new Outcome(paused,resumed,cleared);
    }

    private Outcome recognitionOnly(boolean otherVote,boolean moreAudio,String intent) {
        paused=resumed=cleared=-1;
        time=0;
        owner=0;
        String previous=System.setProperty(FLAG,"true");
        AtdTurns turns;
        try {
            turns=new AtdTurns(this,false,false,true,true,true,
                    new AtdTurns.FollowUp(false,false,false,false,false,true),QuestionTiming.OFF,TurnMode.DUAL);
        } finally {
            if (previous==null) System.clearProperty(FLAG); else System.setProperty(FLAG,previous);
        }
        for (int at=20;at<=1140;at+=20) {
            time=ORIGIN+at;
            if (at<=920) turns.voice(time);
            if (at==260) tick(turns,320,"silent");
            if (at==400) turns.shortHint(owner,"unknown",ORIGIN+320,"具体时间");
            if (at==520) turns.result(owner,1,ORIGIN+440,"具体时间",false,"unknown");
            if (at==580) tick(turns,640,otherVote ? "third_party":"silent");
            if (at==800) turns.result(owner,2,ORIGIN+(moreAudio ? 740:440),"具体时间怎么安排？",false,intent);
            if (at==900) tick(turns,960,"silent");
            turns.inputFrame(time,at<=920 ? 1200:0);
            turns.deferPlayback(time,replying());
        }
        return new Outcome(paused,resumed,cleared);
    }

    @Test void independentProgressRequiresFreshCoverageAfterTheReversiblePause() {
        var got=recognitionOnly(false,true,"unknown");
        assertTrue(got.paused()>0 && got.cleared()>got.paused(),got.toString());
        assertEquals(-1,recognitionOnly(false,false,"unknown").cleared());
        assertEquals(-1,recognitionOnly(true,true,"unknown").cleared());
        for (String kind:List.of("ack","aside","echo"))
            assertEquals(-1,recognitionOnly(false,true,kind).cleared(),kind);
    }

    @Test void aShortQuestionCanEndBeforeTheOldPauseThreshold() {
        for (int end:List.of(260,280,320,460)) {
            var base=run(false,end,"几点","几点","speak","taken");
            if (end==260) assertEquals(new Outcome(-1,-1,900),base);
            else assertEquals(new Outcome(360,end+200,900),base);
            assertEquals(new Outcome(320,-1,900),run(true,end,"几点","几点","speak","taken"));
        }
    }

    @Test void aFadingSpeechVoteDoesNotPauseAnAgreementAnAsideOrAnEcho() {
        for (var input:List.of(List.of("嗯嗯","backchannel"),List.of("妈妈你先走","third_party"),List.of("这句是回放","echo"))) {
            assertEquals(new Outcome(360,540,-1),run(false,340,"",input.get(0),"speak",input.get(1)));
            assertEquals(new Outcome(-1,-1,-1),run(true,340,"",input.get(0),"speak",input.get(1)));
        }
    }

    @Test void aSingleSpeakVoteWaitsForWordsButNeverDelaysAStopCommand() {
        assertEquals(new Outcome(360,-1,900),run(false,840,"","具体时间","speak","taken"));
        assertEquals(new Outcome(540,-1,900),run(true,840,"","具体时间","speak","taken"));
        for (boolean guard:List.of(false,true)) {
            assertEquals(new Outcome(360,-1,900),run(guard,840,"具体时间","具体时间","speak","taken"));
            assertEquals(new Outcome(-1,-1,320),run(guard,280,"停一下","","speak","silent"));
            assertEquals(new Outcome(guard ? -1 : 360,-1,400),run(guard,true,840,"停一下","","speak","silent",400));
        }
    }

    @Test void anUnconfirmedShortQuestionExpiresAndARevisionCanReleaseSooner() {
        assertEquals(new Outcome(320,960,-1),run(true,260,"几点","","speak","silent"));
        assertEquals(new Outcome(320,540,-1),run(true,260,"几点","嗯嗯","speak","backchannel"));
        assertEquals(new Outcome(-1,-1,-1),run(true,260,"几点","","silent","silent"));
        assertEquals(new Outcome(-1,-1,-1),run(true,false,260,"几点","","speak","silent"));
    }

    @Test void freshLanguageMayCatchUpButAnOldDraftCannotPauseOrRenewARevisedQuestion() {
        assertEquals(new Outcome(400,-1,900),run(true,true,260,"几点","几点","speak","taken",400));
        assertEquals(new Outcome(-1,-1,900),run(true,true,260,"几点","几点","speak","taken",420));
        assertEquals(new Outcome(320,540,-1),run(true,260,"几点","具体时间","speak","silent"));
        assertEquals(new Outcome(420,-1,900),run(true,true,840,"具体时间","具体时间","silent","taken",420));
        assertEquals(new Outcome(-1,-1,-1),run(true,260,"那么","","speak","silent"));
        assertEquals(new Outcome(-1,-1,-1),run(true,260,"这么","","speak","silent"));
    }

    @Test void theTwoRecognizersMustAgreeWhenTheDetectorHasNoPositiveVote() {
        var signals=new OverlapSignals(true);
        assertTrue(signals.shortAsr("几点",280,320,0));
        assertFalse(signals.compactQuestion("",-1,320,0));
        assertFalse(signals.compactQuestion("几个人",420,440,0));
        assertTrue(signals.compactQuestion("几点？",420,440,0));
        assertFalse(signals.compactQuestion("几点？",420,700,0));
        signals.clear();
        assertFalse(signals.compactQuestion("几点？",420,440,0));
    }

    @Test void aLateQuestionStartsOnePauseWithAFixedBudget() {
        assertEquals(new Outcome(360,560,900),run(false,true,360,"几点","几点","speak","taken",400));
        assertEquals(new Outcome(400,-1,900),run(true,true,360,"几点","几点","speak","taken",400));
        assertEquals(new Outcome(400,1040,-1),run(true,true,360,"几点","","speak","silent",400));
        assertEquals(new Outcome(400,540,-1),run(true,true,360,"几点","嗯嗯","speak","backchannel",400));
    }

    @Test void aNewSyllableAfterAShortGapCanUseThePriorPositiveVote() {
        var turns=newTurns(true,true);
        paused=resumed=cleared=-1;
        for (int at=60;at<=420;at+=20) {
            time=at+ORIGIN;
            if (at<=340 || at==420) turns.voice(time);
            if (at==260) tick(turns,320,"speak");
            if (at==420) turns.shortHint(owner,"unknown",ORIGIN+280,"具体时间");
            assertEquals(at==420,turns.deferPlayback(time,true));
        }
        assertEquals(420,paused);
        turns.reset(time);
        assertFalse(turns.deferPlayback(time,true));
        assertEquals(420,resumed);
        assertEquals(-1,cleared);
    }

    @Test void onlyConsecutiveSpeechTicksFromTheSameSegmentCanPauseWithoutWords() {
        for (String mode:List.of("consecutive","interrupted","reset","taken")) {
            var t=newTurns(true,true);
            paused=resumed=cleared=-1;
            for (int at=60;at<=900;at+=20) {
                time=at+ORIGIN;
                if (!mode.equals("reset") || at<300 || at>=460) t.voice(time);
                if (at==260) tick(t,320,mode.equals("taken") ? "taken" : "speak");
                if (at==580) tick(t,640,mode.equals("interrupted") ? "silent" : "speak");
                if (at==900) tick(t,960,"speak");
                t.deferPlayback(time,true);
            }
            assertEquals(switch(mode) {
                case "consecutive" -> 580;
                case "taken" -> 360;
                case "reset" -> 900;
                default -> -1;
            },paused,mode);
            assertEquals(-1,cleared);
        }
    }

    @Test void aNoisyOpeningCannotTurnAnAcknowledgementIntoARequest() {
        for (var words:List.of("你是的。","您对的。","恩，好的。"))
            assertEquals(new Outcome(-1,-1,-1),run(true,700,words,words,"speak","speak"));
        assertEquals(new Outcome(320,-1,900),run(true,840,"你是做什么的","你是做什么的","speak","taken"));
    }

    @Test void aLongAcknowledgementCanReachTheFirstTranscriptBeforeAPause() {
        assertEquals(new Outcome(360,540,-1),run(false,700,"","嗯，是的。","speak","backchannel"));
        assertEquals(new Outcome(-1,-1,-1),run(true,700,"","嗯，是的。","speak","backchannel"));
    }
}
