package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class QuestionTimingTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String QUESTION="周末想去爬山，应该准备什么？";

    private static final class Call implements AtdTurns.Sink {
        final AtdTurns turns;
        final NearSpeech vad=new NearSpeech();
        final List<String> actions=new ArrayList<>(), traces=new ArrayList<>();
        long now, end, owner, revision, version;
        Runnable voiceTimeout;
        long timeoutMs;
        boolean speaking;

        Call(boolean first,boolean measured) { this(new QuestionTiming(first,measured)); }

        Call(QuestionTiming timing) {
            turns=new AtdTurns(this,true,true,true,true,true,
                    new AtdTurns.FollowUp(false,false,true,true,true),timing);
        }
        @Override public long inputTime() { return now; }
        @Override public long ordinaryVersion(String text) { return version; }
        @Override public boolean quietSince(long speech) { return vad.last()<=speech; }
        @Override public boolean speechStarting() { return vad.last()==now && !vad.sustained(); }
        @Override public boolean faintSpeechStarting() { return vad.faintOnset(now); }
        @Override public void checkVoiceAfter(long delayMs,Runnable task) {
            assertTrue(delayMs==60 || delayMs==20 || delayMs>=100 && delayMs<=260);
            timeoutMs=delayMs;
            voiceTimeout=task;
        }
        @Override public boolean replying() { return speaking; }
        @Override public boolean audible() { return speaking; }
        @Override public boolean interruptReply(String why) { speaking=false; return true; }
        @Override public void listen(long id,long from) { owner=id; }
        @Override public void recognize(long id,long at,boolean terminal) { actions.add((terminal?"final ":"check ")+at); }
        @Override public void resumeRecognition(long id) { actions.add("resume"); }
        @Override public void prepare(long id,String text) { actions.add("draft "+text); }
        @Override public void discard(long id) { actions.add("discard"); }
        @Override public void commit(long id,String text,boolean reuse) { actions.add((reuse?"reuse ":"start ")+text); }
        @Override public void clarifyMeasurement(long id,String text) { actions.add("clarify "+text); }
        @Override public void trace(String kind,long position) { traces.add(kind+" "+position); }
        @Override public void waitForUser() { actions.add("wait"); }

        void tick(String token,String event,double probability) {
            end+=320;
            now=Math.max(now,end+100);
            var frame=JSON.createObjectNode().put("end_ms",end).put("token",token).put("p_eot",probability);
            if (!event.isEmpty()) frame.putArray("events").addObject().put("type",event).put("start_ms",0);
            turns.tick(frame);
        }
        void silent() { tick("silent","",1); }
        void frame(boolean sound) {
            var pcm=new byte[640];
            if (sound) for (int i=1;i<pcm.length;i+=2) pcm[i]=2;
            frame(pcm);
        }
        void frame(byte[] pcm) {
            now+=20;
            boolean loud=vad.voiced(pcm,now,false);
            if (!loud) turns.quietFrame();
            else if (vad.sustained()) turns.voice(now);
        }
        void sound(int frames) {
            for (int i=0;i<frames;i++) frame(true);
            frame(false);
        }
        void partial(long through,long input,String text) {
            now=input;
            turns.result(owner,++revision,through,text,false,"unknown");
        }
        void settled(String text,double confidence) {
            tick("turn_end","turn_end",confidence);
            turns.result(owner,++revision,end,text,true,"unknown");
        }
        void open(String text) {
            turns.voice(80);
            tick("taken","turn_start",1);
            turns.voice(580);
            partial(560,600,text);
        }
        void firstCheck() {
            now=640;
            turns.quietFirst(now);
        }
        void followUpFrame(long at,int level) {
            now=at;
            var pcm=new byte[640];
            for (int i=0;i<pcm.length;i+=2) pcm[i]=(byte)level;
            boolean loud=vad.voiced(pcm,now,false);
            if (loud && vad.sustained()) { turns.voice(now); return; }
            turns.refreshTail(now,vad.level());
            if (!loud) turns.quietQuestion(now,true);
        }
        void reachEager(String text) {
            silent();
            tick("eager","eager",1);
            partial(end,now,text);
        }
        boolean drafted() { return actions.stream().anyMatch(a->a.startsWith("draft ")); }
        boolean committed() { return actions.stream().anyMatch(a->a.startsWith("reuse ") || a.startsWith("start ")); }
    }

    @Test void anUnfinishedPlanMustNotSpendTheOnlySpeculativeRequestAtEager() {
        for (String prefix:List.of("周末出去还需要。","我准备在书房里放。","郊游时一般要选。","已经有两套，还得。")) {
            var c=new Call(true,true);
            c.open(prefix);
            c.firstCheck();
            c.reachEager(prefix);
            assertFalse(c.drafted(),prefix);
            assertFalse(c.committed());
            c.turns.voice(c.now+20);
            String ask=prefix.replace("。","")+"哪种材料比较方便？";
            c.partial(c.now+40,c.now+80,ask);
            c.turns.quietFirst(c.now+80);
            c.reachEager(ask);
            assertTrue(c.drafted(),c.actions.toString());
            assertEquals(1,c.actions.stream().filter(x->x.startsWith("draft ")).count());
            assertFalse(c.committed());
        }
    }

    @Test void aCompleteQuestionOrAnUnmodifiedProfileRetainsItsRegularSpeculation() {
        for(String text:List.of("这个袋子我还需要吗？","我在外面买什么？","说说日常收纳的方法。")) {
            var c=new Call(true,true);
            c.open(text);
            c.reachEager(text);
            assertTrue(c.drafted(),text);
        }
        for (String complete:List.of("这件事情很重要。","我现在不需要。","完全没必要。","买什么需要带？",
                "已经完成准备。","我打算在窗边放一把椅子。","我还要吗？","我明天需要带吗？")) {
            assertFalse(QuestionTiming.openAction(complete),complete);
        }
        var old=new Call(false,false);
        old.open("我准备在书房里放。");
        old.reachEager("我准备在书房里放。");
        assertTrue(old.drafted());
    }

    @Test void newSpeechAlreadyStartingDoesNotSpendTheOnlyFollowUpDraft() {
        String fragment="那盆花需要晒太阳吗？", full="那盆花需要晒太阳吗，冬天呢？";
        for (int n : List.of(1,2)) {
            var call=new Call(false,true);
            call.open("那盆花");
            call.followUpFrame(600,8);
            call.followUpFrame(620,8);
            for (int i=0;i<n;i++) call.frame(true);
            call.partial(600,call.now,fragment);
            call.partial(620,call.now,fragment);
            assertFalse(call.drafted(),call.actions.toString());
            for (int i=n;i<3;i++) call.frame(true);
            call.turns.voice(960);
            call.partial(940,960,"那盆花需要晒太阳吗，冬");
            call.followUpFrame(980,8);
            call.followUpFrame(1000,8);
            call.partial(980,1100,full);
            call.partial(1000,1100,full);
            assertEquals(List.of("draft "+full),call.actions.stream().filter(a->a.startsWith("draft ")).toList());
            assertFalse(call.actions.contains("discard"));
            assertFalse(call.committed());
        }
    }

    @Test void falseStartRechecksAnEligibleQuestionOnlyOnceAndNeverIgnoresCorrections() {
        String q="需要先铺一层纸吗？";
        for (boolean revised : List.of(false,true)) {
            var call=new Call(false,true);
            call.open("需要先铺");
            call.followUpFrame(600,8);
            call.followUpFrame(620,8);
            call.frame(true);
            call.partial(600,640,q);
            call.partial(620,640,q);
            assertFalse(call.drafted());
            if (revised) call.partial(640,640,"等一下，先别说。");
            call.followUpFrame(660,8);
            call.followUpFrame(680,8);
            assertEquals(revised ? 0 : 1,call.actions.stream().filter(a->a.equals("draft "+q)).count());
            assertFalse(call.committed());
        }
    }

    @Test void quietFollowUpMustNotReviveAProtectedOrOldPartialAfterAFaintOnset() {
        for (String hint : List.of("unknown","aside","echo","ack")) {
            var call=new Call(true,true);
            call.open("花瓶平时放");
            call.followUpFrame(600,0);
            call.followUpFrame(620,0);
            call.followUpFrame(640,0);
            byte[] onset=new byte[640];
            for (int i=608;i<640;i+=2) onset[i]=110;
            call.frame(onset);
            assertTrue(call.faintSpeechStarting());
            String question="花瓶平时放哪里好？";
            call.partial(600,660,question);
            call.partial(620,660,question);
            assertFalse(call.drafted());
            call.turns.result(call.owner,++call.revision,640,question,false,hint);
            call.followUpFrame(680,0);
            call.partial(680,680,question);
            assertEquals("unknown".equals(hint),call.drafted(),hint);
            assertFalse(call.committed());
        }
    }

    @Test void spokenInstructionsCanRequestADraftButNeverEndTheTurnByThemselves() {
        for (String text:List.of("我已经有花盆了，告诉我怎么换土。","先等一下，讲讲如何保养。","请介绍哪些地方适合拍照。")) {
            var call=new Call(false,true);
            call.open(text);
            call.followUpFrame(600,8);
            call.followUpFrame(620,8);
            call.partial(600,700,text);
            assertTrue(call.drafted(),text);
            assertFalse(call.committed(),text);
        }
        for (String text:List.of("告诉我怎么办理预约。","先说如何转账。","我想知道怎么。","朋友在讲课。",
                "告诉我如何查询账号。","如果不去，说说怎么改。","说说什么价格，","告诉我哪个更适合我，然后。"))
            assertFalse(QuestionTiming.instruction(text),text);
    }

    @Test void firstQuietFrameOnlyRefreshesRecognitionAndDoesNotDuplicateTheNormalCheck() {
        String q="雨天穿运动鞋合适吗？";
        var call=new Call(false,false);
        call.open(q);
        call.followUpFrame(600,104);
        call.followUpFrame(600,104);
        assertEquals(List.of("check 600"),call.actions);
        assertTrue(call.traces.contains("tail_refresh 580"));
        call.partial(600,600,q);
        assertFalse(call.drafted());
        call.followUpFrame(620,12);
        assertEquals(List.of("check 600","draft "+q),call.actions);
        assertTrue(call.traces.contains("tail_check 580"));
        assertFalse(call.committed());
    }

    @Test void quantifiedFollowUpHasFreshAsrButStillNeedsTheNormalDelayAndTwoCoverages() {
        String q="六个人用多大的茶几？";
        var call=new Call(false,true);
        call.open(q);
        call.followUpFrame(600,41);
        call.followUpFrame(620,14);
        call.partial(600,720,q);
        call.followUpFrame(740,0);
        assertEquals(List.of("check 600"),call.actions);
        call.followUpFrame(760,0);
        assertEquals(List.of("check 600","draft "+q),call.actions);
        call.reachEager(q);
        call.silent();
        call.settled(q,.78);
        assertFalse(call.committed());
        call.silent();
        assertTrue(call.actions.contains("reuse "+q));
        var changed=new Call(false,true);
        changed.open("六个人用多大的");
        changed.followUpFrame(600,0);
        changed.partial(600,700,q);
        changed.partial(600,720,q);
        changed.followUpFrame(760,0);
        assertFalse(changed.drafted());
        changed.partial(800,820,q);
        assertTrue(changed.drafted());
        changed.turns.voice(840);
        assertTrue(changed.actions.contains("discard"));
    }

    @Test void busyRecognitionRetainsOneRefreshUnlessNewPcmArrives() {
        for (int extra:new int[]{55,56}) {
            var call=new Call(false,false);
            call.open("家里的窗帘");
            call.followUpFrame(600,100);
            call.followUpFrame(620,extra);
            call.followUpFrame(640,8);
            assertEquals(extra==55?List.of("check 600"):List.of("check 600","check 620"),call.actions);
            assertFalse(call.drafted());
        }
    }

    @Test void noFirstFrameRefreshForWeakProtectedStaleOrAlreadyCoveredAudio() {
        var covered=new Call(false,false);
        covered.open(QUESTION);
        covered.partial(580,600,QUESTION);
        covered.followUpFrame(600,18);
        assertTrue(covered.actions.isEmpty());
        for (String hint:List.of("echo","aside","ack")) {
            var call=new Call(false,false);
            call.open(QUESTION);
            call.turns.result(call.owner,++call.revision,560,QUESTION,false,hint);
            call.followUpFrame(600,8);
            assertTrue(call.actions.isEmpty());
        }
        var weak=new Call(false,false);
        weak.speaking=true;
        weak.turns.softVoice(80,60);
        weak.tick("taken","turn_start",1);
        weak.speaking=false;
        weak.turns.voice(580);
        weak.partial(560,600,QUESTION);
        weak.followUpFrame(600,14);
        assertTrue(weak.actions.isEmpty());
        for (String text:List.of("取消转账","我要改到周六","我想预约明天上午三点","停一下")) {
            var call=new Call(false,false);
            call.open(text);
            call.followUpFrame(600,8);
            assertTrue(call.actions.isEmpty(),text);
        }
    }

    @Test void firstNeedsNewCoverageNotJustARepeatOrALargerRevision() {
        var call=new Call(true,false);
        call.open("周末想去爬山");
        call.firstCheck();
        call.partial(640,800,QUESTION);
        call.partial(640,820,QUESTION);
        assertEquals(List.of("check 640","check 800"),call.actions);
        call.partial(800,840,QUESTION);
        assertEquals(List.of("check 640","check 800","draft "+QUESTION),call.actions);
        assertTrue(call.traces.containsAll(List.of("first_check 580","first_ready 800")));
        call.reachEager(QUESTION);
        call.settled(QUESTION,.78);
        assertFalse(call.committed());
        call.silent();
        assertEquals("reuse "+QUESTION,call.actions.get(call.actions.size()-1));
        assertEquals(1,call.actions.stream().filter(a->a.startsWith("draft ")).count());
    }

    @Test void isolatedNoiseBlocksEarlyDecisionsButDoesNotCancelAnIdenticalFinal() {
        var before=new Call(true,true);
        before.open(QUESTION);
        before.firstCheck();
        before.sound(1);
        before.partial(640,800,QUESTION);
        assertFalse(before.drafted());
        for (int frames:new int[]{1,2}) {
            for (boolean first:new boolean[]{true,false}) {
                var call=new Call(first,true);
                call.open(QUESTION);
                call.firstCheck();
                call.partial(640,800,QUESTION);
                call.reachEager(QUESTION);
                assertTrue(call.drafted());
                call.sound(frames);
                call.silent();
                call.settled(QUESTION,.78);
                assertFalse(call.committed());
                assertTrue(call.traces.contains("eot_guarded 1600"));
                call.silent();
                assertTrue(call.actions.contains("reuse "+QUESTION));
                assertFalse(call.actions.contains("discard"));
            }
        }
        var resumed=new Call(true,true);
        resumed.open(QUESTION);
        resumed.firstCheck();
        resumed.partial(640,800,QUESTION);
        resumed.sound(3);
        assertTrue(resumed.actions.contains("discard"));
        assertFalse(resumed.committed());
    }

    private Call endOnSound(boolean first,boolean measured,int frames,double probability) {
        var call=new Call(first,measured);
        call.open(QUESTION);
        call.firstCheck();
        call.partial(640,800,QUESTION);
        call.reachEager(QUESTION);
        call.silent();
        call.now=1700-frames*20L;
        for (int i=0;i<frames;i++) call.frame(true);
        call.settled(QUESTION,probability);
        return call;
    }

    private static byte[] weakFrame(int floor,int peak,int count) {
        var pcm=new byte[640];
        for (int i=0;i<320;i++) {
            int value=i<320-count ? floor : peak;
            pcm[2*i]=(byte)value;
            pcm[2*i+1]=(byte)(value>>8);
        }
        return pcm;
    }

    private Call settleOnWeakFrame(boolean enabled,int floor,byte[] last) {
        return settleOnWeakFrame(enabled,false,floor,last);
    }

    private Call settleOnWeakFrame(boolean enabled,boolean measured,int floor,byte[] last) {
        var call=new Call(enabled,measured);
        call.open(QUESTION);
        call.firstCheck();
        call.partial(640,800,QUESTION);
        call.reachEager(QUESTION);
        call.silent();
        call.now=1620;
        for (int i=0;i<3;i++) call.frame(weakFrame(floor,0,0));
        call.frame(last);
        call.settled(QUESTION,.95);
        return call;
    }

    @Test void lateSpeechKeepsOneDetectionPeriodWithoutExtendingSilence() {
        for (boolean resumes:new boolean[]{true,false}) {
            var call=settleOnWeakFrame(true,true,8,weakFrame(8,-32,14));
            assertEquals(220,call.timeoutMs);
            call.frame(true);
            call.voiceTimeout.run();
            assertFalse(call.committed());
            assertEquals(100,call.timeoutMs);
            if (resumes) {call.frame(true); call.frame(true);}
            call.voiceTimeout.run();
            assertEquals(!resumes,call.committed());
        }
    }

    @Test void scheduledTimeoutMustNotTreatAQueuedInputBurstAsSilence() {
        for (String next:List.of("quiet","burst","lost","reset")) {
            var call=settleOnWeakFrame(true,true,8,weakFrame(8,-32,14));
            assertEquals(220,call.timeoutMs);
            var late=call.voiceTimeout;
            switch (next) {
                case "quiet" -> {call.frame(false); assertTrue(call.committed());}
                case "burst" -> {call.frame(true); call.frame(true); call.frame(true);}
                case "reset" -> call.turns.reset(call.now);
            }
            late.run();
            assertEquals(next.equals("quiet") || next.equals("lost"),call.committed(),next);
            assertTrue(call.actions.stream().filter(a->a.startsWith("reuse ")).count()<=1);
        }
    }

    @Test void weakOnsetIsOnlyAOneFrameGuardAndNeverCountsTowardThreeStrongFrames() {
        for (int floor:new int[]{0,8}) {
            var call=settleOnWeakFrame(true,floor,weakFrame(floor,-32,14));
            assertFalse(call.committed());
            assertFalse(call.vad.sustained());
            assertEquals(60,call.timeoutMs);
            call.frame(true);
            call.frame(true);
            assertFalse(call.actions.contains("discard"));
            // 定时事件先于恰好落在 60 ms 的第三个强音帧到达。
            call.voiceTimeout.run();
            assertEquals(20,call.timeoutMs);
            assertFalse(call.committed());
            call.frame(true);
            assertTrue(call.actions.containsAll(List.of("resume","discard")));
            call.voiceTimeout.run();
            assertFalse(call.committed());
        }
    }

    @Test void weakOnsetReleasesAtTheNextQuietFrameOrOnInputLoss() {
        for (boolean disconnected:new boolean[]{false,true}) {
            var call=settleOnWeakFrame(true,0,weakFrame(4,48,12));
            assertFalse(call.committed());
            if (!disconnected) call.frame(false);
            else call.voiceTimeout.run();
            assertEquals(60,call.timeoutMs);
            assertTrue(call.actions.contains("reuse "+QUESTION));
            assertFalse(call.actions.contains("discard"));
        }
        var partial=settleOnWeakFrame(true,0,weakFrame(4,48,12));
        partial.frame(true);
        partial.voiceTimeout.run();
        assertEquals(20,partial.timeoutMs);
        partial.voiceTimeout.run();
        assertTrue(partial.committed());
    }

    @Test void quietCodesFlatNoiseIsolatedClicksAndDisabledTimingNeverWaitForAFaintOnset() {
        for (byte[] last:List.of(weakFrame(0,0,0),weakFrame(8,0,0),weakFrame(20,20,16),
                weakFrame(0,500,1),weakFrame(8,16,16),weakFrame(28,36,16))) {
            var call=settleOnWeakFrame(true,8,last);
            assertNull(call.voiceTimeout);
            assertTrue(call.committed());
        }
        assertTrue(settleOnWeakFrame(true,20,weakFrame(2,32,16)).committed());
        assertTrue(settleOnWeakFrame(false,0,weakFrame(2,32,16)).committed());
    }

    @Test void onsetAroundARealEndWaitsOnlyForTheNextQuietFrame() {
        for (boolean first:new boolean[]{true,false}) {
            var call=endOnSound(first,!first,1,.95);
            assertFalse(call.committed());
            assertTrue(call.traces.contains("end_voice_pending 1700"));
            assertNotNull(call.voiceTimeout);
            assertEquals(60,call.timeoutMs);
            if (first) call.frame(true);
            assertFalse(call.committed());
            call.frame(false);
            assertEquals(first?1740:1720,call.now);
            assertTrue(call.traces.contains("end_voice_released "+call.now));
            assertTrue(call.actions.contains("reuse "+QUESTION));
            assertFalse(call.actions.contains("discard"));
            call.voiceTimeout.run();
            assertEquals(1,call.actions.stream().filter(a->a.startsWith("reuse ")).count());
            assertEquals(1,call.actions.stream().filter(a->a.startsWith("draft ")).count());
        }
    }

    @Test void thirdFrameReopensTheSameWindowAndOldTimeoutCannotApproveIt() {
        var call=endOnSound(true,true,1,.95);
        var timeout=call.voiceTimeout;
        call.frame(true);
        call.frame(true);
        assertTrue(call.traces.contains("end_voice_resumed 1740"));
        assertTrue(call.actions.containsAll(List.of("resume","discard")));
        assertFalse(call.committed());
        timeout.run();
        call.turns.result(call.owner,++call.revision,1600,QUESTION,true,"unknown");
        assertFalse(call.committed());
        call.frame(false);
        call.tick("taken","turn_start",1);
        String revised="爬山的话，遇到下雨要准备什么？";
        call.partial(2040,2140,revised);
        call.settled(revised,.95);
        timeout.run();
        assertEquals(1,call.owner);
        assertEquals(List.of("start "+revised),call.actions.stream()
                .filter(a->a.startsWith("reuse ") || a.startsWith("start ")).toList());
    }

    @Test void secondFrameCanBeTheFirstSignAtFinalWithoutAPreviousDraftOrEager() {
        var call=new Call(true,false);
        call.open(QUESTION);
        call.silent();
        call.silent();
        call.silent();
        call.now=1660;
        call.frame(true);
        call.frame(true);
        call.settled(QUESTION,.95);
        assertFalse(call.drafted());
        assertFalse(call.committed());
        call.frame(true);
        assertEquals(1720,call.now);
        assertTrue(call.actions.contains("resume"));
        call.voiceTimeout.run();
        assertFalse(call.committed());
    }

    @Test void interruptedInputHasABoundedFallbackButStaleCallbacksCannotRelease() {
        for (String state:List.of("no-input","changed","reset")) {
            var call=endOnSound(true,true,2,.95);
            assertNotNull(call.voiceTimeout);
            if (state.equals("changed")) call.version++;
            if (state.equals("reset")) call.turns.reset(call.now);
            call.voiceTimeout.run();
            call.voiceTimeout.run();
            assertEquals(state.equals("no-input"),call.committed(),state);
            assertEquals(state.equals("no-input")?1:0,call.traces.stream()
                    .filter(t->t.startsWith("end_voice_timeout ")).count());
        }
    }

    @Test void ordinarySilenceDisabledSwitchAndLowConfidenceKeepTheirTiming() {
        for (var call:List.of(endOnSound(true,true,0,.95),endOnSound(false,false,2,.95))) {
            assertTrue(call.committed());
            assertNull(call.voiceTimeout);
        }
        var low=endOnSound(true,true,1,.59);
        low.frame(false);
        low.silent();
        low.silent();
        assertFalse(low.committed());
        low.silent();
        assertTrue(low.committed());
        assertNull(low.voiceTimeout);
        assertTrue(low.traces.contains("eot_release 2560"));
    }

    @Test void highConfidenceWithdrawalNeedsANewFinalEvenAfterRepeatedContinuation() {
        var call=new Call(true,true);
        call.open(QUESTION);
        call.firstCheck();
        call.partial(640,800,QUESTION);
        call.silent();
        call.silent();
        call.tick("turn_end","turn_end",.95);
        assertTrue(call.actions.contains("final 1280"));
        call.turns.voice(call.now);
        long oldEnd=call.end;
        call.turns.result(call.owner,++call.revision,oldEnd,QUESTION,true,"unknown");
        assertTrue(call.actions.contains("discard"));
        assertTrue(call.traces.contains("stale_final 1280"));
        call.partial(call.now,call.now+40,QUESTION+"还想问");
        call.silent();
        call.silent();
        call.silent();
        assertEquals(1,call.actions.stream().filter(s->s.startsWith("final ")).count());
        call.silent();
        assertTrue(call.actions.contains("final 2560"));
        assertFalse(call.committed());
        long recovered=call.end;
        call.turns.voice(call.now);
        call.turns.result(call.owner,++call.revision,recovered,QUESTION,true,"unknown");
        assertTrue(call.traces.contains("stale_final 2560"));
        call.silent();
        call.silent();
        call.silent();
        assertEquals(2,call.actions.stream().filter(s->s.startsWith("final ")).count());
        call.silent();
        assertTrue(call.actions.contains("final 3840"));
        call.silent();
        assertFalse(call.committed());
        call.turns.result(call.owner,++call.revision,oldEnd,QUESTION,true,"unknown");
        assertFalse(call.committed());
        String revised="周末想去爬山，要不要带雨衣？";
        call.turns.result(call.owner,++call.revision,3840,revised,true,"unknown");
        call.silent();
        assertEquals(3,call.actions.stream().filter(s->s.startsWith("final ")).count());
        assertEquals(List.of("start "+revised),call.actions.stream()
                .filter(s->s.startsWith("start ") || s.startsWith("reuse ")).toList());
    }

    @Test void freshTurnStartOrResetClearsTheRecoveryDeadline() {
        for (boolean reset:new boolean[]{false,true}) {
            var call=new Call(true,true);
            call.open(QUESTION);
            call.firstCheck();
            call.partial(640,800,QUESTION);
            call.silent();
            call.silent();
            call.tick("turn_end","turn_end",.95);
            call.turns.voice(call.now);
            if (reset) call.turns.reset(call.now);
            else call.tick("taken","turn_start",1);
            for (int i=0;i<6;i++) call.silent();
            assertEquals(1,call.actions.stream().filter(s->s.startsWith("final ")).count());
            assertFalse(call.committed());
        }
    }

    @Test void onlyAnActualLateEndCanArmTheNewRecoveryPath() {
        for (boolean timeout:new boolean[]{false,true}) {
            var call=new Call(true,true);
            call.open(QUESTION);
            call.firstCheck();
            call.partial(640,800,QUESTION);
            call.silent();
            call.silent();
            call.now=1460;
            call.turns.voice(call.now);
            var frame=JSON.createObjectNode().put("token",timeout?"silent":"turn_end")
                    .put("end_ms",call.end+=320).put("p_eot",.95);
            frame.putArray("events").addObject().put("type","turn_end").put("trigger",timeout?"timeout":"model");
            call.turns.tick(frame);
            assertFalse(call.actions.contains("final 1280"));
            for (int i=0;i<4;i++) call.silent();
            assertEquals(!timeout,call.actions.contains("final 2560"));
            assertFalse(call.committed());
        }
    }

    @Test void punctuationCorrectionsAlsoRevokeAFirstDraft() {
        var call=new Call(true,false);
        call.open(QUESTION);
        call.firstCheck();
        call.partial(640,800,QUESTION);
        assertTrue(call.drafted());
        call.reachEager(QUESTION);
        String corrected=QUESTION.replace("？","。");
        call.settled(corrected,.95);
        assertTrue(call.actions.contains("discard"));
        assertTrue(call.actions.contains("start "+corrected));
        assertFalse(call.actions.contains("reuse "+QUESTION));
    }

    @Test void resumingBeforeOrAfterEagerRevokesWithoutAnotherSpeculativeRequest() {
        for (boolean eager:new boolean[]{false,true}) {
            var call=new Call(true,true);
            call.open(QUESTION);
            call.firstCheck();
            call.partial(640,800,QUESTION);
            if (eager) call.reachEager(QUESTION);
            call.turns.voice(call.now+20);
            call.turns.result(call.owner,++call.revision,call.now,QUESTION,true,"unknown");
            assertTrue(call.actions.contains("discard"));
            assertFalse(call.committed());
            call.partial(call.now+40,call.now+60,"不是爬山，我要改成游泳。");
            call.turns.quietFirst(call.now+80);
            assertEquals(1,call.actions.stream().filter(a->a.startsWith("draft ")).count());
        }
    }

    @Test void updateOrResetCannotAuthorizeThePreviousRevision() {
        for (boolean reset:new boolean[]{false,true}) {
            var call=new Call(true,true);
            call.open(QUESTION);
            call.firstCheck();
            call.partial(640,800,QUESTION);
            call.reachEager(QUESTION);
            call.silent();
            if (reset) call.turns.reset(call.now);
            else call.version++;
            call.settled(QUESTION,.7);
            assertFalse(call.committed());
            call.silent();
            assertFalse(call.actions.contains("reuse "+QUESTION));
            assertTrue(call.actions.contains("discard"));
            assertEquals(!reset,call.actions.contains("start "+QUESTION));
        }
    }

    @Test void ordinaryQuestionsNeedMeaningAndNotJustAQuestionMark() {
        for (String text:List.of(QUESTION,"我想带孩子去看电影，怎么选座位？","我想给朋友寄包裹，要注意什么？",
                "阳台种菜需要什么工具","我想在家学英语，应该怎么安排。","练习的时候需要戴头盔吗？","我准备搬家，怎么整理书本？")) {
            assertTrue(QuestionTiming.ordinary(text),text);
        }
        for (String text:List.of("给张先生寄包裹，姓名怎么写？","我叫王小明，地址怎么办？","明天八点怎么走？",
                "帮忙查一下号码１３９吗？","有人打钱到账了吗？","不是这个，改成跑步好吗？","能帮我撤销预订吗？",
                "这个怎么办？","那件事怎么样？","价格可能会变吗？","我周末去爬山，然后？","我想问问怎么？",
                "我想问问应该带什么，然后","我去爬山，需要什么，","我想去爬山？","信用卡密码怎么找回？",
                "充电宝可以托运吗？","可以解锁捡来的手机吗？","取消后接着办好吗？","我想报一下数字三五七？",
                "王小明怎么联系？","李明的联系方式是什么？","从南山路怎么去公园？","送到北京朝阳区怎么收费？",
                "张小华今天在哪儿？","我住深圳幸福路，怎么去公园？","住在黄河路，怎么坐公交？",
                "怎么查看微信聊天记录？","可以打开相册看照片吗？","你知道我家在哪儿吗？","我想带把刀去露营，允许吗？")) {
            assertFalse(QuestionTiming.ordinary(text),text);
            var call=new Call(true,true);
            call.open(text);
            call.firstCheck();
            call.partial(640,800,text);
            call.partial(800,880,text);
            assertFalse(call.drafted(),text);
            assertFalse(call.committed(),text);
        }
    }

    @Test void weakUnownedAndProtectedInputCannotAccelerate() {
        var weak=new Call(true,true);
        weak.speaking=true;
        weak.turns.softVoice(80,60);
        weak.tick("taken","turn_start",1);
        weak.speaking=false;
        weak.turns.voice(580);
        weak.partial(560,600,QUESTION);
        weak.firstCheck();
        weak.partial(640,800,QUESTION);
        assertTrue(weak.actions.isEmpty());
        for (String hint:List.of("ack","aside","echo")) {
            var call=new Call(true,true);
            call.open(QUESTION);
            call.firstCheck();
            call.now=800;
            call.turns.result(call.owner,++call.revision,640,QUESTION,false,hint);
            assertFalse(call.drafted(),hint);
        }
        var invalid=new Call(true,true);
        invalid.version=-1;
        invalid.open(QUESTION);
        invalid.firstCheck();
        invalid.partial(640,800,QUESTION);
        assertFalse(invalid.drafted());
    }

    @Test void ordinaryAdviceAboutAnExperienceOrObjectIsNotAnExactField() {
        for (String text:List.of("第一次去图书馆，怎么借书？","我想买一台电脑，主要写作，怎么选？",
                "我买了一盆绿萝，平时怎么养？","打算买一张餐桌，怎么选尺寸？","第一次露营，应该带什么？",
                "我想在家泡一杯茶，需要什么工具？")) {
            var call=new Call(true,true);
            call.open(text);
            call.firstCheck();
            call.partial(640,780,text);
            assertTrue(call.drafted(),text);
            assertFalse(call.committed(),text);
        }
        for (String text:List.of("我想买一张票，怎么选座？","我想买一张演出票，要准备什么？",
                "想买一台电脑和一只鼠标，怎么付款？","我想买一台电脑和一张桌子，怎么运回家？",
                "一共买一台电脑，怎么开发票？","第一章怎么读？","第一次序号怎么填？","一号楼怎么走？",
                "去第一排，怎么选座位？","第一次去医院，挂号需要什么？","买一张卡怎么开通？",
                "第一次付款怎么确认？","第壹次怎么登记？","第一次去露营，带三个人怎么收费？",
                "我想买一台电脑，价格是多少？","我想买１台电脑，怎么选？","买一张餐桌，地址怎么写？")) {
            assertFalse(QuestionTiming.ordinary(text),text);
        }
    }

    @Test void protectedOrFutureCallbacksCannotBecomeFreshEvidenceForTheSameWords() {
        var call=new Call(true,true);
        call.open(QUESTION);
        call.firstCheck();
        call.turns.result(call.owner,++call.revision,760,QUESTION,false,"unknown");
        assertTrue(call.traces.contains("stale_asr 760"));
        call.now=800;
        call.turns.result(call.owner,++call.revision,640,QUESTION,false,"aside");
        call.partial(800,840,QUESTION);
        assertFalse(call.drafted());
        call.turns.voice(880);
        call.partial(880,920,QUESTION);
        call.now=940;
        call.turns.quietFirst(940);
        call.partial(940,1020,QUESTION);
        assertTrue(call.drafted());
        call.turns.result(call.owner,++call.revision,900,QUESTION,false,"echo");
        assertFalse(call.actions.contains("discard"));
        call.turns.result(call.owner,++call.revision,1020,QUESTION,false,"echo");
        assertTrue(call.actions.contains("discard"));
        assertFalse(call.committed());
    }

    private static Call waitingForHandoff(String text,boolean enabled) {
        var call=new Call(new QuestionTiming(true,true,enabled));
        call.open(text);
        // 前一答尚未交出发言权，按电话入口的行为，这一段只记输入和静音，无追问起草资格。
        for (int t=600;t<=960;t+=20) {
            call.now=t;
            call.turns.quietFrame(0);
            if (t==820) call.partial(780,t,text);
        }
        return call;
    }

    @Test void lateHandoffRecoversOnlyAnAlreadyStableFollowUpAndWaitsForTheRealEnd() {
        for (String q:List.of("房间里应该怎么摆？","三个人用要准备多大的锅？","那没车怎么过去呢？")) {
            var call=waitingForHandoff(q,true);
            call.turns.quietQuestion(call.now,true);
            assertFalse(call.drafted(),"只有一份覆盖末音的文字");
            for (int t=980;t<=1300;t+=20) {
                call.now=t;
                call.turns.quietFrame(0);
                if (t==1180) call.partial(1140,t,q);
                call.turns.quietQuestion(call.now,true);
            }
            assertEquals(List.of("draft "+q),call.actions);
            assertFalse(call.committed());
            call.silent();
            call.silent();
            call.silent();
            call.settled(q,.98);
            assertTrue(call.actions.contains("reuse "+q));
        }
    }

    @Test void lateHandoffCannotOpenAWindowForDisputedOrUnconfirmedSpeech() {
        for (String mode:List.of("disabled","old","change","guarded","noise","gap","timeout","cut","risk","job","wrongClock")) {
            String q=switch(mode) {
                case "risk" -> "我的密码是什么？";
                case "job" -> "帮我预约明天可以吗？";
                default -> "公交车站怎么走？";
            };
            var call=waitingForHandoff(q,!mode.equals("disabled"));
            int target=mode.equals("timeout") ? 1600:1140;
            if (mode.equals("cut")) call.turns.afterHandoff();
            for (int t=980;t<=target;t+=20) {
                call.now=t;
                if (!(mode.equals("gap") && t==1000)) call.turns.quietFrame(mode.equals("noise") && t==1020?60:0);
            }
            String text=mode.equals("change")?"地图怎么查？":q;
            call.turns.result(call.owner,++call.revision,mode.equals("old")?780:1020,text,false,
                    mode.equals("guarded")?"aside":"unknown");
            call.turns.quietQuestion(target+(mode.equals("wrongClock")?20:0),true);
            assertFalse(call.drafted(),mode);
            assertFalse(call.committed(),mode);
        }
    }

    @Test void recoveredPreparationDoesNotShortenConfirmationOrReleaseAnIncompleteAnswer() {
        for (double confidence:new double[]{.78,.48}) {
            for (String q:List.of("天气冷的话怎么办？","三个人需要多大的房间？","那没有工具呢？")) {
                var call=waitingForHandoff(q,true);
                call.partial(900,960,q);
                call.turns.quietQuestion(960,true);
                assertEquals(List.of("draft "+q),call.actions);
                call.silent();
                call.silent();
                // 让判轮慢于已采集的连续静音，覆盖原有单拍与低把握多拍分支。
                int end=confidence<.6?2560:1600;
                for (int at=980;at<=end+100;at+=20) {
                    call.now=at;
                    call.turns.quietFrame(0);
                    if (call.end+420==at && call.end+320<end) call.silent();
                }
                call.settled(q,confidence);
                assertEquals(end,call.end);
                assertFalse(call.committed(),q+" 确认期间");
                for (int i=0;i<(confidence<.6?3:1);i++) {
                    assertFalse(call.committed(),q+" 真实静音票 "+i);
                    for (int j=0;j<16;j++) {
                        call.now+=20;
                        call.turns.quietFrame(0);
                    }
                    call.silent();
                }
                assertTrue(call.actions.contains("reuse "+q),call.actions.toString());
            }
        }
    }

    @Test void newSpeechCancelsAQuestionRecoveredAfterTheNormalOpportunity() {
        String q="小厨房怎么收纳？";
        var call=waitingForHandoff(q,true);
        call.partial(900,960,q);
        call.turns.quietQuestion(960,true);
        assertEquals(List.of("draft "+q),call.actions);
        call.now=1040;
        call.turns.voice(call.now);
        assertTrue(call.actions.contains("discard"));
        assertFalse(call.committed());
    }

    @Test void enablingMeasuredEndPreservesExistingConfirmedFollowUpWithoutEager() {
        String text="玻璃杯应该怎么包？";
        for (boolean measured:new boolean[]{false,true}) {
            var call=new Call(false,measured);
            call.open(text);
            call.now=640;
            call.turns.quietQuestion(call.now,true);
            call.partial(640,820,text);
            call.silent();
            call.silent();
            call.silent();
            call.settled(text,.78);
            assertTrue(call.actions.contains("reuse "+text));
            assertEquals(1,call.traces.stream().filter("eot_release 1600"::equals).count());
            assertFalse(call.traces.contains("eot_measured 1600"));
        }
    }

    @Test void measuredEndDoesNotRequireTheFirstDraftSwitch() {
        for (boolean first:new boolean[]{false,true}) {
            for (boolean measured:new boolean[]{false,true}) {
                var call=new Call(first,measured);
                call.open(QUESTION);
                call.firstCheck();
                call.partial(640,800,QUESTION);
                assertEquals(first,call.drafted());
                call.reachEager(QUESTION);
                call.silent();
                call.settled(QUESTION,.60);
                assertEquals(measured,call.committed());
                assertTrue(call.traces.containsAll(List.of("last_voice 580","turn_end 1600","eot_hold 1600")));
                assertEquals(measured,call.traces.contains("eot_measured 1600"));
                call.silent();
                assertEquals(1,call.actions.stream().filter(a->a.equals("reuse "+QUESTION)).count());
            }
        }
    }

    @Test void lowConfidenceRetainsAllThreeTicksEvenOnTheExistingFollowUpPath() {
        String text="花盆底下需要留孔吗？";
        var call=new Call(true,true);
        call.open(text);
        call.now=640;
        call.turns.quietQuestion(call.now,true);
        call.partial(640,820,text);
        call.reachEager(text);
        call.silent();
        call.settled(text,.599);
        assertTrue(call.traces.contains("eot_low 1600"));
        call.silent();
        call.silent();
        assertFalse(call.committed());
        call.silent();
        assertTrue(call.actions.contains("reuse "+text));
        assertTrue(call.traces.contains("eot_release 2560"));
    }

    @Test void finalCannotVoteForItselfOrOverrideRiskSilenceAndFreshness() {
        for (String problem:List.of("unstable","insufficient","conflict","risk","late","protected","revised")) {
            String text=problem.equals("risk")?"我的订单号码是什么？":QUESTION;
            var call=new Call(false,true);
            call.open(text);
            call.silent();
            call.tick("eager","eager",1);
            if (!problem.equals("unstable")) call.partial(call.end,call.now,text);
            if (problem.equals("conflict")) call.tick("third_party","",1);
            else if (!problem.equals("insufficient")) call.silent();
            call.tick("turn_end","turn_end",.89);
            if (problem.equals("late")) call.now=call.end+320;
            call.turns.result(call.owner,++call.revision,call.end,problem.equals("revised")?text+"。":text,
                    true,problem.equals("protected")?"aside":"unknown");
            assertFalse(call.committed(),problem);
            assertFalse(call.traces.contains("eot_measured "+call.end),problem);
            call.silent();
            assertTrue(call.committed(),problem);
        }
    }

    @Test void versionZeroIsReservedForAnUninterruptedInitialQuestion() {
        var dialogue=new AtdDialogue();
        assertTrue(dialogue.initial());
        assertEquals(0,dialogue.ordinaryVersion(QUESTION));
        assertEquals(-1,dialogue.ordinaryVersion("我想预约明天晚餐。"));
        var first=dialogue.request(QUESTION);
        dialogue.accept(first);
        assertFalse(dialogue.initial());
        assertEquals(-1,dialogue.ordinaryVersion(QUESTION));
        dialogue.finished(QUESTION,"带好饮用水。",true,true);
        assertTrue(dialogue.ordinaryVersion("爬山需要带外套吗？")>0);
        var paused=new AtdDialogue();
        paused.pause();
        assertFalse(paused.initial());
        assertEquals(-1,paused.ordinaryVersion(QUESTION));
        var restricted=new AtdDialogue();
        restricted.finished("充电宝可以托运吗？","请核对规定。",true,true);
        assertEquals(-1,restricted.ordinaryVersion("那随身带可以吗？"));
        var unheard=new AtdDialogue();
        unheard.finished(QUESTION,"",true,false);
        assertEquals(-1,unheard.ordinaryVersion("爬山需要带外套吗？"));
    }

    @Test void measurementWarningIsBoundToTheMatchingFinalNotAnEarlierRevision() {
        String q="量出两米，应该买多长？";
        for (boolean conflict:List.of(true,false)) {
            var call=new Call(true,true);
            call.open(q);
            call.tick("eager","eager",1);
            call.tick("turn_end","turn_end",1);
            call.turns.result(call.owner,++call.revision,call.end-20,q,true,"unknown",true);
            assertFalse(call.actions.contains("clarify "+q));
            call.turns.result(call.owner,++call.revision,call.end,q,true,"unknown",conflict);
            assertEquals(conflict,call.actions.contains("clarify "+q),call.actions.toString());
            assertEquals(!conflict,call.actions.contains("reuse "+q) || call.actions.contains("start "+q));
        }
    }
}
