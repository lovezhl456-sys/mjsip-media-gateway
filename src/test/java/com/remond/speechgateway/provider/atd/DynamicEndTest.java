package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.atd.control.DetectorEvents;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 同一组 PCM、转写覆盖、ATD 拍和回调时间。只比较 Java 本轮提交，不引入模型和播放耗时。 */
class DynamicEndTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String QUESTION="周末想去爬山，应该准备什么？";
    private enum Mode { DAILY, MEASURED, DYNAMIC }
    private enum Change {
        NONE, FOLLOW_UP, FOLLOW_TIMEOUT, FOLLOW_UP_RESTART, WEAK, WEAK_AT_END, FOLLOW_UP_WEAK, GAP, RESTART,
        DISAGREE, TIMEOUT, STALE, REVISION, VERSION, LATE, ASIDE, QUIET_WORD, SINGLE_FRAME
    }

    private static final class Replay implements AtdTurns.Sink {
        final DetectorEvents detector=new DetectorEvents();
        final NearSpeech vad=new NearSpeech();
        final AtdDialogue dialogue=new AtdDialogue();
        final AtdTurns turns;
        final List<Long> commits=new ArrayList<>(), preparations=new ArrayList<>();
        final List<String> marks=new ArrayList<>(), requests=new ArrayList<>();
        long now,owner,revision;
        boolean reused,resumed,discarded;

        Replay(Mode mode) {
            turns=new AtdTurns(this,true,true,true,true,true,
                    new AtdTurns.FollowUp(false,false,true,true,false),
                    new QuestionTiming(false,mode!=Mode.DAILY,mode==Mode.DYNAMIC));
        }
        @Override public long inputTime() { return now; }
        @Override public long ordinaryVersion(String text) { return dialogue.ordinaryVersion(text); }
        @Override public boolean quietSince(long speech) { return vad.last()<=speech; }
        @Override public boolean speechStarting() { return vad.last()==now && !vad.sustained(); }
        @Override public boolean softEnding() { return vad.softEnding(); }
        @Override public boolean faintSpeechStarting() { return vad.faintOnset(now); }
        @Override public boolean replying() { return false; }
        @Override public boolean audible() { return false; }
        @Override public boolean interruptReply(String why) { return false; }
        @Override public void listen(long epoch,long at) { owner=epoch; }
        @Override public void recognize(long epoch,long at,boolean terminal) { requests.add(now+" "+at+" "+terminal); }
        @Override public void resumeRecognition(long epoch) { resumed=true; }
        @Override public void prepare(long epoch,String text) { preparations.add(now); }
        @Override public void discard(long epoch) { discarded=true; }
        @Override public void commit(long epoch,String text,boolean reuse) { commits.add(now); reused=reuse; }
        @Override public void trace(String kind,long at) { marks.add(kind); }
        @Override public void waitForUser() { }

        private void frame(int amplitude,Change change) {
            var pcm=new byte[640];
            for (int i=0;i<pcm.length;i+=2) {
                pcm[i]=(byte)amplitude;
                pcm[i+1]=(byte)(amplitude>>8);
            }
            boolean loud=vad.voiced(pcm,now,false);
            if (!loud && !(change==Change.GAP && now==1780)) turns.quietFrame(vad.level());
            if (loud && vad.sustained()) turns.voice(now);
            else if (dialogue.ordinaryFollowUp()) turns.quietQuestion(now,true);
        }

        Replay run(int speech,int eager,double probability,String text,Change change) {
            return run(speech,eager,probability,text,change,1600);
        }

        Replay run(int speech,int eager,double probability,String text,Change change,int end) {
            if (change==Change.FOLLOW_UP || change==Change.FOLLOW_TIMEOUT || change==Change.FOLLOW_UP_RESTART || change==Change.FOLLOW_UP_WEAK)
                dialogue.finished("周末适合去哪玩？","可以去郊外。",true,true);
            // 默认终点在 1600 ms，每拍到达时近端已多处理 100 ms。两份增量必须来自定稿前。
            for (now=20;now<=end+1400;now+=20) {
                boolean restart=change==Change.RESTART && now>=1780 && now<=1820
                        || change==Change.FOLLOW_UP_RESTART && now>=2060 && now<=2100;
                boolean weak=change==Change.WEAK && now==1780
                        || (change==Change.WEAK_AT_END || change==Change.FOLLOW_UP_WEAK) && now==end+60;
                int strong=change==Change.QUIET_WORD && now<=speech-160
                        || change==Change.SINGLE_FRAME && now<=speech-20 ? 3500 : 512;
                frame(now<=speech || restart ? strong : weak ? 80 : 8,change);
                if (now%320==100 && now>320) {
                    long edge=now-100;
                    String token=edge==320 ? "taken" : edge==eager ? "eager" : edge==end ? "turn_end"
                            : edge==end+320 && change==Change.DISAGREE ? "third_party"
                            : edge==end+640 && change==Change.FOLLOW_UP_RESTART ? "speak"
                            : edge<=speech ? "speak" : "silent";
                    var tick=JSON.createObjectNode().put("k",edge/320-1).put("end_ms",edge)
                            .put("playing",false).put("token",token).put("p_eot",probability);
                    if ((change==Change.TIMEOUT || change==Change.FOLLOW_TIMEOUT) && edge==end) tick.put("rule","silence_timeout_turn_end");
                    turns.tick(detector.accept(tick));
                }
                if (now==speech+100) turns.result(owner,++revision,speech+(change==Change.STALE?-20:40),text,false,"unknown");
                if (now==eager+100) turns.result(owner,++revision,eager,text,false,"unknown");
                if (now==(change==Change.LATE ? end+200 : end+100))
                    turns.result(owner,++revision,end,change==Change.REVISION?"下雨时应该穿什么？":text,
                            true,change==Change.ASIDE?"aside":"unknown");
                if (change==Change.VERSION && now==1760) dialogue.pause();
                if (change==Change.RESTART && now==1840) turns.result(owner,++revision,1600,text,true,"unknown");
            }
            return this;
        }
    }

    private static Replay replay(Mode mode,int speech,double p,Change change) {
        return new Replay(mode).run(speech,speech<=640?960:1280,p,QUESTION,change);
    }

    private static void compare(int speech,double p,Change change,long daily,long measured,long dynamic) {
        var a=replay(Mode.DAILY,speech,p,change);
        var b=replay(Mode.MEASURED,speech,p,change);
        var c=replay(Mode.DYNAMIC,speech,p,change);
        assertEquals(List.of(daily),a.commits,a.marks.toString());
        assertEquals(List.of(measured),b.commits,b.marks.toString());
        assertEquals(List.of(dynamic),c.commits,c.marks.toString());
        assertEquals(a.preparations,b.preparations);
        assertEquals(b.preparations,c.preparations);
        assertEquals(a.requests,b.requests);
        assertEquals(b.requests,c.requests);
        assertTrue(a.reused && b.reused && c.reused);
        assertEquals(dynamic<measured,c.marks.contains(p<.60?"eot_dynamic_low":"eot_dynamic"));
    }

    @Test void mediumCanFinishBetweenDetectorTicksAfterThreeTicksOfAudioSilence() {
        compare(820,.75,Change.NONE,2020,2020,1780);
        compare(900,.75,Change.NONE,2020,2020,1860);
        compare(960,.75,Change.LATE,2020,2020,1920);
        compare(980,.75,Change.NONE,2020,2020,2020);
        compare(740,.75,Change.NONE,2020,1700,1700);
        compare(900,.95,Change.NONE,1700,1700,1700);
    }

    @Test void lowRequiresTwoMoreSilentTicksEvenOnFollowUp() {
        compare(440,.45,Change.NONE,2660,2660,2340);
        compare(440,.45,Change.FOLLOW_UP,2020,2660,2340);
        compare(440,.45,Change.DISAGREE,2660,2660,2660);
        compare(440,.45,Change.WEAK,2660,2660,2660);
    }

    @Test void aWeakFrameBeforeTheEndCallbackAlsoBlocksTheOlderShortcuts() {
        compare(740,.75,Change.WEAK_AT_END,2020,1700,2020);
        compare(440,.75,Change.FOLLOW_UP_WEAK,1700,1700,2020);
        compare(440,.75,Change.FOLLOW_UP,1700,1700,1700);
    }

    @Test void firstSilentTickAloneCanCommitBeforeTheCallerContinuesAFollowUp() {
        // 第一拍回调在 2020 ms，近端于 2060、2080、2100 ms 连续三帧发声，第二拍在 2340 ms 才到。
        var daily=replay(Mode.DAILY,440,.45,Change.FOLLOW_UP_RESTART);
        assertEquals(List.of(2020L),daily.commits);
        for (var mode:List.of(Mode.MEASURED,Mode.DYNAMIC)) {
            var guarded=replay(mode,440,.45,Change.FOLLOW_UP_RESTART);
            assertEquals(daily.preparations,guarded.preparations);
            assertTrue(guarded.discarded && guarded.resumed);
            assertTrue(guarded.commits.isEmpty());
        }
    }

    @Test void veryLateEndKeepsExistingFollowUpTimeButStillChecksTheLastQuietFrames() {
        String question="两个人买多大的？";
        var daily=new Replay(Mode.DAILY).run(500,960,.45,question,Change.FOLLOW_UP,2240);
        var dynamic=new Replay(Mode.DYNAMIC).run(500,960,.45,question,Change.FOLLOW_UP,2240);
        assertEquals(List.of(2660L),daily.commits);
        assertEquals(daily.commits,dynamic.commits,dynamic.marks.toString());
        var late=new Replay(Mode.DYNAMIC).run(500,960,.45,question,Change.FOLLOW_TIMEOUT,2240);
        assertEquals(daily.commits,late.commits,late.marks.toString());
        var shortPause=new Replay(Mode.DYNAMIC).run(500,960,.45,question,Change.FOLLOW_TIMEOUT,1600);
        assertEquals(List.of(2660L),shortPause.commits);
        var weak=new Replay(Mode.DYNAMIC).run(500,960,.45,question,Change.FOLLOW_UP_WEAK,2240);
        assertEquals(List.of(3300L),weak.commits,weak.marks.toString());
    }

    @Test void sustainedWeakEndingPreservesTheFullVoteButOneTaperFrameDoesNot() {
        var weak=replay(Mode.DYNAMIC,740,.75,Change.QUIET_WORD);
        assertEquals(List.of(2020L),weak.commits);
        assertFalse(weak.marks.contains("eot_measured"));
        var taper=replay(Mode.DYNAMIC,740,.75,Change.SINGLE_FRAME);
        assertEquals(List.of(1700L),taper.commits);
    }

    @Test void fullPostEndAudioCanOnlyReplaceADelayedSecondSilentCallback() {
        for (var mode:List.of("normal","duplicate","weak","gap","disagree","late","missing","stale")) {
            var proof=new EndEvidence();
            for(int frame=480;frame<=1700;frame+=20)proof.frame(frame,7,false);
            proof.partial(500,460,false,false);
            proof.partial(mode.equals("duplicate")?500:780,460,true,false);
            proof.partial(960,460,true,mode.equals("stale"));
            proof.begin(1600,460,960,960,1700,true,true);
            for(int frame=1720;frame<=2300;frame+=20) {
                if (frame==2020 && !mode.equals("missing"))
                    proof.tick(mode.equals("disagree")?"third_party":"silent");
                if (mode.equals("gap") && frame==2200) continue;
                proof.frame(frame,mode.equals("weak") && frame==2280?66:7,false);
                if (frame<2300)assertFalse(proof.ready(frame));
            }
            assertEquals(mode.equals("normal"),proof.ready(mode.equals("late")?2320:2300),mode);
        }
    }

    @Test void incompleteEvidenceCannotBuyAnEarlyCommit() {
        for (var change:List.of(Change.WEAK,Change.GAP,Change.STALE,Change.TIMEOUT,Change.ASIDE,Change.VERSION,Change.REVISION)) {
            var c=replay(Mode.DYNAMIC,900,.75,change);
            assertEquals(List.of(2020L),c.commits,change+" "+c.marks);
            if (change==Change.REVISION || change==Change.VERSION) assertFalse(c.reused);
        }
        for (var q:List.of("四个人用多大的桌子？","我不想爬山，怎么安排？","可能会下雨，怎么安排？",
                "周末去爬山，然后","地址怎么修改？","第一次去露营，准备什么？")) {
            var c=new Replay(Mode.DYNAMIC).run(900,1280,.75,q,Change.NONE);
            assertFalse(c.marks.contains("eot_dynamic"),q);
            assertTrue(c.commits.stream().allMatch(t->t>=2020),q);
        }
    }

    @Test void callerRestartWithdrawsTheDraftAndRejectsTheOldFinal() {
        for (var speech:List.of(440,900)) {
            var c=replay(Mode.DYNAMIC,speech,speech==440?.45:.75,Change.RESTART);
            assertTrue(c.discarded && c.resumed,c.marks.toString());
            assertTrue(c.commits.isEmpty());
            assertTrue(c.marks.contains("stale_final"));
        }
    }
}
