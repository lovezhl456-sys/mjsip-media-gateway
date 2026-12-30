package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AtdTurnsTest implements AtdTurns.Sink {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> actions = new ArrayList<>();
    private AtdTurns turns = new AtdTurns(this,true);
    private boolean speaking;
    private boolean muted;
    private final List<String> events=new ArrayList<>();
    private int end;
    private long owner, input;
    @Override public long inputTime() { return input; }

    @Override public void trace(String name,long at) { events.add(name); }
    @Override public void waitForUser() { actions.add("wait"); }
    @Override public boolean replying() { return speaking; }
    @Override public boolean audible() { return speaking && !muted; }
    @Override public boolean interruptReply(String why) { speaking=false; actions.add("stop");return true; }
    @Override public void listen(long epoch,long from) { owner=epoch; }
    @Override public void recognize(long epoch,long end,boolean terminal) { actions.add(terminal?"final":"check"); }
    @Override public void resumeRecognition(long epoch) { actions.add("reopen"); }
    @Override public void prepare(long epoch,String text) { actions.add("draft "+text); }
    @Override public void discard(long epoch) { actions.add("withdraw"); }
    @Override public void commit(long epoch,String text,boolean reuse) { actions.add((reuse?"reuse ":"start ")+text); }

    private void tick(String token,String...kinds) {
        var t=JSON.createObjectNode().put("token",token).put("end_ms",end+=320);
        var arr=t.putArray("events");
        for (String kind:kinds) arr.addObject().put("type",kind).put("start_ms",0);
        turns.tick(t);
    }
    private void prepare(String text) {
        turns.voice(80);
        tick("taken","turn_start");
        turns.result(owner,1,320,text,false,"unknown");
        tick("eager","eager");
        turns.result(owner,2,640,text,false,"unknown");
        assertEquals(List.of("check"),actions);
        tick("silent");
    }

    @Test void missingHandoffEventStillNeedsFreshFinalAndHonoursARevision() {
        turns.afterHandoff();
        prepare("请查周二营业时间");
        tick("turn_end");
        assertEquals(List.of("check","draft 请查周二营业时间","final"), actions);
        assertTrue(events.contains("handoff_end_recovered"));
        turns.result(owner,3,end,"请查周五营业时间",true,"unknown");
        assertEquals(List.of("check","draft 请查周二营业时间","final","withdraw","start 请查周五营业时间"),actions);
    }

    @Test void withdrawnEarlyDraftDoesNotPreventRecoveryOfTheActualSentenceEnd() {
        turns.afterHandoff();
        prepare("周二晚上七点");
        turns.voice(end + 60);
        tick("speak");
        tick("eager","eager");
        turns.result(owner,3,end,"周二晚上七点四人靠窗",false,"unknown");
        tick("silent");
        tick("turn_end");
        assertTrue(events.contains("handoff_end_recovered"));
        turns.result(owner,4,end,"周二晚上七点四人靠窗",true,"unknown");
        assertEquals(List.of("check","draft 周二晚上七点","withdraw","check","final",
                "start 周二晚上七点四人靠窗"),actions);
    }

    @Test void fiveQuietTicksRecoverHandoffButNewSpeechCancelsInFlightFinal() {
        turns.afterHandoff();
        prepare("请查周二营业时间");
        for (int i=0; i<3; i++) tick("silent");
        assertFalse(actions.contains("final"));
        tick("silent");
        assertEquals("final",actions.get(actions.size()-1));
        turns.voice(end+20);
        turns.result(owner,3,end,"请查周二营业时间",true,"unknown");
        assertEquals(List.of("check","draft 请查周二营业时间","final","reopen","withdraw"),actions);
    }

    @Test void ordinaryEagerOrIncompleteNumberCannotTriggerHandoffRecovery() {
        prepare("请查周二营业时间");
        for (int i=0; i<8; i++) tick("silent");
        assertFalse(actions.contains("final"));
        turns.reset(end);
        turns.afterHandoff();
        turns.voice(end+60);
        tick("taken","turn_start");
        turns.result(owner,1,end,"我的订单号码是七",false,"unknown");
        tick("eager","eager");
        turns.result(owner,2,end,"我的订单号码是七",false,"unknown");
        for (int i=0; i<8; i++) tick("silent");
        assertFalse(actions.contains("final"));
    }

    @Test void stableFinalCanPrepareDuringHoldButResumeCancelsIt() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(120);
        tick("taken","turn_start");
        turns.result(owner,1,320,"需要确认时间",false,"unknown");
        endpoint(.42);
        turns.result(owner,2,end,"需要确认时间",true,"unknown");
        assertEquals(List.of("final","draft 需要确认时间"),actions);
        tick("silent");
        tick("resumed","resumed");
        assertEquals(List.of("final","draft 需要确认时间","reopen","withdraw"),actions);
    }

    @Test void unfinishedMandarinNeedsMoreInputEvenAfterDetectorStops() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(80);
        tick("taken","turn_start");
        turns.result(owner,1,320,"我今天想说的就是",false,"unknown");
        endpoint(.74);
        turns.result(owner,2,end,"我今天想说的就是",true,"unknown");
        tick("silent");
        tick("silent");
        assertEquals(List.of("final"),actions);
        turns.voice(end+60);
        assertEquals(List.of("final","reopen"),actions);
    }

    @Test void bookingPrefixWaitsForTheRestWithoutDelayingTheFinal() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(120);
        tick("taken","turn_start");
        turns.result(owner,1,320,"我想约周三晚上七点。",false,"unknown");
        tick("eager","eager");
        turns.result(owner,2,640,"我想约周三晚上七点。",false,"unknown");
        assertEquals(List.of("check"),actions);
        finish("我想约周三晚上七点。");
        assertEquals(List.of("check","final","start 我想约周三晚上七点。"),actions);
        assertTrue(TaskState.bookingPrefix("打算约明天"));
        assertTrue(TaskState.bookingPrefix("我想预订下周日中午十二点半。"));
        assertTrue(TaskState.bookingPrefix("预约三位，周三晚上八点"));
        assertTrue(TaskState.bookingPrefix("我想约周一晚上七点靠窗"));
        for (String text:List.of("改成星期日","请核对预约明天","我想预约后天还有空吗"))
            assertFalse(TaskState.bookingPrefix(text),text);
    }

    @Test void earlyQuestionNeedsStableTextAndCanStillBeWithdrawn() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(100);
        tick("taken","turn_start");
        turns.voice(540);
        turns.result(owner,1,540,"这个办法可行吗？",false,"unknown");
        turns.quietQuestion(700,true);
        assertTrue(actions.isEmpty());
        turns.quietQuestion(720,true);
        assertEquals(List.of("check"),actions);
        turns.result(owner,2,720,"这个办法可行吗？",false,"unknown");
        assertEquals(List.of("check","draft 这个办法可行吗？"),actions);
        turns.voice(800);
        assertEquals(List.of("check","draft 这个办法可行吗？","withdraw"),actions);
        assertFalse(events.contains("eager"));
    }

    private void earlyQuestion(boolean enabled,String confirmed) {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(100);
        tick("taken","turn_start");
        turns.voice(560);
        tick("taken");
        turns.result(owner,1,560,"怎么判断到位了吗？",false,"unknown");
        turns.quietQuestion(740,enabled);
        turns.result(owner,2,740,"怎么判断到位了吗？",false,"unknown");
        tick("eager","eager");
        endpoint(.42);
        input=end+1700;
        turns.result(owner,3,end,confirmed,true,"unknown");
    }

    @Test void stableQuestionWaitsForRealSilenceEvenWhenInputHasAdvanced() {
        earlyQuestion(true,"怎么判断到位了吗？");
        assertTrue(events.contains("eot_hold"));
        assertFalse(events.contains("eot_release"));
        assertTrue(actions.get(actions.size()-1).equals("final"));
        tick("silent");
        assertTrue(events.contains("eot_release"));
        assertEquals("reuse 怎么判断到位了吗？",actions.get(actions.size()-1));
    }

    @Test void revisedOrDisabledQuestionDoesNotShortenHold() {
        for (var text:List.of("怎么判断到位了吗？","这个还可以继续做吗？")) {
            actions.clear();events.clear();end=0;input=0;
            earlyQuestion(text.startsWith("这个"),text);
            tick("silent");
            tick("silent");
            assertFalse(events.contains("eot_release"));
            tick("silent");
            assertTrue(events.contains("eot_release"));
        }
    }

    @Test void speakingAgainBeforeQuestionConfirmationWithdrawsDraft() {
        earlyQuestion(true,"怎么判断到位了吗？");
        turns.voice(end+160);
        assertTrue(actions.contains("withdraw"));
        assertFalse(actions.stream().anyMatch(s->s.startsWith("reuse") || s.startsWith("start")));
    }

    @Test void noEarlySpeakingForUnsafeOrUnfinishedQuestion() {
        for (String text:List.of("这个办法怎么样然后","帮我确认办理退款吗？","不对改为周四吗","请帮我转账吗","给我报一下号码是12？")) {
            actions.clear();
            turns=new AtdTurns(this,true,true,true,true);
            end=0;
            turns.voice(100);
            tick("taken","turn_start");
            turns.voice(580);
            turns.result(owner,1,580,text,false,"unknown");
            turns.result(owner,2,700,text,false,"unknown");
            turns.quietQuestion(760,true);
            assertTrue(actions.isEmpty(),text);
        }
    }

    @Test void bookingPrefixCanStillPrefetchOnTheNextQuietTick() {
        turns=new AtdTurns(this,true,true,true,true);
        prepare("我想约周三晚上七点三个人靠门。");
        assertEquals(List.of("check","draft 我想约周三晚上七点三个人靠门。"),actions);
    }

    @Test void earlyMandarinDraftStillNeedsEndpointAndSameFinal() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(120);
        tick("taken","turn_start");
        turns.result(owner,1,320,"营业时间是几点",false,"unknown");
        tick("eager","eager");
        assertEquals(List.of("check"),actions);
        turns.result(owner,2,640,"营业时间是几点",false,"unknown");
        assertEquals(List.of("check","draft 营业时间是几点"),actions);
        tick("silent");
        endpoint(.72);
        turns.result(owner,3,end,"营业时间是几点",true,"unknown");
        assertEquals(List.of("check","draft 营业时间是几点","final"),actions);
        tick("silent");
        assertEquals("reuse 营业时间是几点",actions.get(3));
    }

    @Test void noEarlyDraftForDigitsUnfinishedSpeechCommandsOrLateCoverage() {
        for (String text:List.of("我的号码是六零三九二","确认办理退款","我刚才想说的就是","hold on","什么时候开门")) {
            turns=new AtdTurns(this,true,true,true,true);
            end=0;
            actions.clear();
            turns.voice(80);
            tick("taken","turn_start");
            turns.result(owner,1,320,text,false,"unknown");
            tick("eager","eager");
            turns.result(owner,2,text.equals("什么时候开门")?540:640,text,false,"unknown");
            assertEquals(List.of("check"),actions,text);
        }
    }

    @Test void earlyDraftWithdrawnOnContinuationNoStaleReuse() {
        turns=new AtdTurns(this,true,true,true,true);
        turns.voice(80);
        tick("taken","turn_start");
        turns.result(owner,1,320,"改成明天上午",false,"unknown");
        tick("eager","eager");
        turns.result(owner,2,640,"改成明天上午",false,"unknown");
        turns.voice(800);
        tick("resumed","resumed");
        endpoint(.97);
        turns.result(owner,3,end,"改成明天上午十点",true,"unknown");
        assertEquals(List.of("check","draft 改成明天上午","withdraw","final","start 改成明天上午十点"),actions);
    }

    @Test void interruptionPermitsEarlyDraftOnlyAfterTakingTheFloor() {
        turns=new AtdTurns(this,true,true,true,true);
        speaking=true;
        turns.voice(120);
        tick("taken","turn_start");
        turns.result(owner,1,320,"请改成周日",false,"request");
        tick("eager","eager");
        turns.result(owner,2,640,"请改成周日",false,"request");
        assertEquals(List.of("stop","check","draft 请改成周日"),actions);
        endpoint(.95);
        turns.result(owner,3,end,"请改成周日",true,"unknown");
        assertEquals("reuse 请改成周日",actions.get(4));
    }
    private void finish(String text) {
        tick("turn_end","turn_end");
        turns.result(owner,10,end,text,true,"unknown");
    }

    @Test void prefetchStartsOnceThenWaitsForBothSignals() {
        prepare("next Monday");
        assertEquals(List.of("check","draft next Monday"),actions);
        tick("silent");
        tick("turn_end","turn_end");
        assertEquals("final",actions.get(2));
        turns.result(owner,3,end,"next Monday",true,"unknown");
        turns.result(owner,4,end,"not Monday",true,"unknown");
        assertEquals(List.of("check","draft next Monday","final","reuse next Monday"),actions);
    }

    @Test void correctionAndDelayedResult() {
        prepare("Friday");
        turns.result(owner,3,960,"not Friday",false,"unknown");
        turns.result(owner,2,640,"Friday",false,"unknown");
        finish("Monday");
        assertEquals(List.of("check","draft Friday","withdraw","final","start Monday"),actions);
    }

    @Test void resumeDiscardsAndDoesNotRedraft() {
        prepare("Friday");
        tick("resumed","resumed");
        turns.voice(end+80);
        tick("eager","eager");
        turns.result(owner,6,end,"actually Monday",false,"unknown");
        tick("silent");
        finish("actually Monday");
        assertEquals(List.of("check","draft Friday","withdraw","check","final","start actually Monday"),actions);
    }

    @Test void noEagerStillAnswersAndEmptyAudioIsNotARequest() {
        tick("taken","turn_start");
        finish("");
        tick("turn_end","turn_start","turn_end");
        turns.result(owner,2,end,"how late",true,"unknown");
        assertEquals(List.of("final","final","start how late"),actions);
    }

    @Test void prefetchDisabledAndSensitiveOperationUseFinal() {
        prepare("cancel the order");
        finish("cancel the order");
        assertEquals(List.of("check","final","start cancel the order"),actions);
        turns=new AtdTurns(this,false);
        end=0;
        prepareAfterReset();
        assertTrue(actions.stream().noneMatch(v->v.startsWith("draft")));
    }
    private void prepareAfterReset() {
        actions.clear();
        prepare("today");
        finish("today");
        assertEquals(List.of("check","final","start today"),actions);
    }

    @Test void durationCanQualifyAStandalonePauseButNotAnOrderChange() {
        for (String command:List.of("Hold on for a minute", "Please wait one second", "请先停一停","请暂停"))
            assertEquals(TurnIntent.PAUSE,TurnIntent.of(command,false));
        for (String other:List.of("Stop the payment", "Don't stop", "我不想停","暂停订阅", "Please wait for a minute and then read that"))
            assertNotEquals(TurnIntent.PAUSE,TurnIntent.of(other,false));
    }

    @Test void isolatedConsonantNeedsAWeakConfirmedRequestAndNoOtherInstruction() {
        for (String phrase:List.of("a stop","I stop","bus stop","don't stop","please stop the order","Q stop and cancel"))
            assertFalse(TurnIntent.shortPause(phrase));
        speaking=true;
        turns.softVoice(80,20);
        turns.hint(owner,"request",460);
        tick("taken","turn_start");
        finish("S stop.");
        assertEquals(List.of("stop","final","wait"),actions);
        tick("taken","turn_start");
        finish("S stop.");
        assertEquals("start S stop.",actions.get(actions.size()-1));
    }

    @Test void weakVoiceCanPauseOnceWhileWaitingForAsrAndNeverCommitItself() {
        speaking=true;
        turns.softVoice(80,20);
        turns.result(owner,1,380,"please",false,"unknown");
        turns.softVoice(720,20);
        assertTrue(turns.deferPlayback(720,true));
        turns.softVoice(940,20);
        assertFalse(turns.deferPlayback(940,true));
        assertFalse(turns.deferPlayback(960,true));
        assertTrue(actions.isEmpty());
        turns.hint(owner,"ack",980);
        turns.afterBreath(1000);
        assertTrue(speaking);
        turns.hint(owner,"request",1160);
        assertEquals(List.of("stop"),actions);
    }

    @Test void breathWithoutConfirmedNearVoiceCannotAuthorizeAnAnswer() {
        speaking=true;
        turns.afterBreath(200);
        assertTrue(actions.isEmpty());
        turns.voice(460);
        turns.afterBreath(480);
        turns.afterBreath(500);
        assertEquals(List.of("stop"),actions);
        tick("silent");
        tick("silent");
        assertEquals(List.of("stop"),actions);
    }

    @Test void disconnectionAndPreviousEpochCannotAuthorizeAnything() {
        prepare("hi");
        long previous=owner;
        turns.reset(end);
        tick("turn_end","turn_end");
        turns.result(previous,5,end,"hi",true,"unknown");
        tick("taken","turn_start");
        turns.result(previous,7,end,"late",false,"request");
        finish("tomorrow");
        assertEquals(List.of("check","draft hi","withdraw","final","start tomorrow"),actions);
    }

    @Test void fastBargeWinsOnceEvenBeforeTheAtdEvent() {
        speaking=true;
        turns.voice(100);
        turns.hint(owner,"request",240);
        assertFalse(speaking);
        tick("taken","turn_start");
        finish("stop talking");
        // 用户只要求停下。停声之后不能再向 LLM 请求一句答复。
        assertEquals(List.of("stop","final","wait"),actions);
        tick("taken","turn_start");
        finish("when do you open");
        assertEquals(List.of("stop","final","wait","final","start when do you open"),actions);
    }

    @Test void uncertainOverlapFreezesAndAckRestoresSameQueue() {
        speaking=true;
        turns.voice(100);
        tick("taken","turn_start");
        turns.voice(380);
        turns.result(owner,1,380,"uh",false,"unknown");
        assertTrue(turns.deferPlayback(400,true));
        turns.hint(owner,"ack",440);
        assertFalse(turns.deferPlayback(460,true));
        turns.hint(owner,"request",320);
        assertTrue(speaking);
        assertTrue(events.containsAll(List.of("near_candidate","playback_paused","playback_resumed")));
        assertEquals(List.of(),actions);
    }

    @Test void namesOrBackgroundBeforeAtdMustNotPauseTheAnswer() {
        speaking=true;
        turns.voice(80);
        turns.voice(460);
        turns.result(owner,1,460,"Annie",false,"unknown");
        assertFalse(turns.deferPlayback(480,true));
        turns.hint(owner,"aside",520);
        tick("taken","turn_start");
        tick("silent","turn_end");
        assertFalse(events.contains("playback_paused"));
        assertTrue(speaking);
    }

    @Test void boundedPauseNeverTurnsIntoAnIndefiniteMute() {
        speaking=true;
        turns.voice(80);
        tick("taken","turn_start");
        turns.voice(370);
        turns.result(owner,1,370,"well",false,"unknown");
        assertTrue(turns.deferPlayback(380,true));
        turns.voice(580);
        assertFalse(turns.deferPlayback(600,true));
        assertFalse(turns.deferPlayback(620,true));
        assertTrue(speaking);
    }

    @Test void ackFollowedByACorrectionWinsOnlyOnce() {
        speaking=true;
        turns.voice(100);
        turns.hint(owner,"ack",190);
        tick("taken","turn_start");
        turns.result(owner,1,460,"嗯，改到周四",false,"unknown");
        turns.hint(owner,"request",500);
        finish("改到周四，时间不变");
        assertEquals(List.of("stop","final","start 改到周四，时间不变"),actions);
        assertEquals(1,events.stream().filter("floor_taken"::equals).count());
    }

    @Test void renewedSpeechBlocksQueuedFirstFrameThroughShortGaps() {
        speaking=muted=true;
        turns.voice(100);
        assertTrue(turns.deferPlayback(320,false));
        turns.result(owner,1,400,"the blue one",false,"unknown");
        assertTrue(turns.deferPlayback(540,false));
        tick("taken","turn_start");
        assertFalse(turns.deferPlayback(640,false));
        assertEquals(List.of("stop"),actions);
    }

    @Test void explicitNewTopicRetiresQueuedAnswerBeforeAtd() {
        speaking=muted=true;
        turns.voice(100);
        turns.result(owner,1,400,"new question",false,"unknown");
        assertFalse(speaking);
        assertEquals(List.of("stop"),actions);
    }

    @Test void apparentAckBeforeAnyPlaybackDoesNotReleaseAnObsoleteAnswer() {
        speaking=muted=true;
        turns.voice(120);
        turns.hint(owner,"ack",240);
        assertTrue(turns.deferPlayback(280,false));
        tick("taken","turn_start");
        turns.result(owner,1,540,"yeah and here's the rest",false,"unknown");
        assertFalse(speaking);
        finish("yeah and here's the rest of the question");
        assertEquals(List.of("stop","final","start yeah and here's the rest of the question"),actions);
        assertFalse(events.contains("playback_resumed"));
    }

    @Test void verifiedShortAckBeforePlaybackRestoresTheQueuedAnswerAtFinal() {
        speaking=muted=true;
        turns.voice(100);
        turns.result(owner,1,220,"mm",false,"ack");
        assertTrue(turns.deferPlayback(240,false));
        tick("taken","turn_start");
        tick("silent","turn_end");
        turns.result(owner,2,end,"mm",true,"ack");
        assertTrue(speaking);
        assertFalse(turns.deferPlayback(680,false));
        assertEquals(List.of("final"),actions);
        assertTrue(events.contains("playback_resumed"));
    }

    @Test void incompleteNegationWaitsAndReopensForCorrection() {
        tick("taken","turn_start");
        finish("No, it's wrong.");
        assertEquals(List.of("final"),actions);
        turns.voice(end+180);
        tick("taken","resumed");
        tick("turn_end","turn_end");
        turns.result(owner,12,end,"No, it's wrong. Make it Thursday",true,"unknown");
        assertEquals(List.of("final","reopen","final","start No, it's wrong. Make it Thursday"),actions);
    }

    @Test void shortAckDoesNotSeizePlayback() {
        speaking=true;
        turns.voice(90);
        turns.hint(owner,"ack",270);
        tick("taken","turn_start");
        tick("turn_end","turn_end");
        assertTrue(speaking);
        assertEquals(List.of(),actions);
    }

    @Test void newSpeechExplicitlyReopensAfterATerminalAndLateFinalIsIgnored() {
        prepare("book");
        tick("turn_end","turn_end");
        int oldEnd=end;
        turns.voice(end+160);
        turns.result(owner,3,oldEnd,"book",true,"unknown");
        tick("taken","turn_start");
        finish("look up a booking");
        assertEquals(List.of("check","draft book","final","reopen","withdraw",
                "final","start look up a booking"),actions);
    }

    @Test void rejectedDraftFallsBackExactlyOnce() {
        prepare("good morning");
        turns.draftFailed(owner);
        finish("good morning");
        assertEquals(List.of("check","draft good morning","final","start good morning"),actions);
    }

    private void endpoint(Object probability) {
        var tick=JSON.createObjectNode().put("token","turn_end").put("end_ms",end+=320);
        tick.set("p_eot",JSON.valueToTree(probability));
        tick.putArray("events").addObject().put("type","turn_end");
        turns.tick(tick);
    }

    @Test void lowConfidenceRunsAsrInParallelButWithholdsDraftUntilThreeProcessedTicks() {
        prepare("几点开门");
        endpoint(.59);
        input=end+1200; // 输入领先检测时，不能只因本机时钟前进便播放。
        turns.result(owner,3,end,"几点开门",true,"unknown");
        tick("silent");
        tick("silent");
        assertEquals(List.of("check","draft 几点开门","final"),actions);
        tick("silent");
        tick("silent");
        assertEquals("reuse 几点开门",actions.get(3));
        assertEquals(4,actions.size());
        assertTrue(events.containsAll(List.of("eot_hold","eot_release")));
    }

    @Test void confidenceEdgesAndInvalidFieldsPreserveCompatibility() {
        for (Object probability:List.of(.60,.89,.90,1.0,1.01,-.01,"0.2",false,Double.NaN)) {
            turns=new AtdTurns(this,false);
            end=0;
            actions.clear();
            tick("taken","turn_start");
            endpoint(probability);
            turns.result(owner,1,end,"查一下营业时间",true,"unknown");
            if (probability.equals(.60) || probability.equals(.89)) {
                assertEquals(List.of("final"),actions);
                tick("silent");
            }
            assertEquals(List.of("final","start 查一下营业时间"),actions,probability.toString());
        }
    }

    @Test void continuationDuringLongPauseRevokesEvenAnAlreadyFinalizedDraft() {
        prepare("周五过去");
        endpoint(.2);
        int firstEnd=end;
        turns.result(owner,3,end,"周五过去",true,"unknown");
        tick("silent");
        tick("silent");
        turns.voice(end+160);
        turns.result(owner,4,firstEnd,"周五过去",true,"unknown");
        tick("taken","turn_start");
        endpoint(.94);
        turns.result(owner,5,end,"周五过去改成周六",true,"unknown");
        assertEquals(List.of("check","draft 周五过去","final","reopen","withdraw",
                "final","start 周五过去改成周六"),actions);
        assertTrue(events.contains("stale_final"));
        assertFalse(events.contains("eot_release"));
    }

    @Test void detectorOnlyContinuationWinsAtBoundaryAndRecoversWithoutTurnStart() {
        tick("taken","turn_start");
        endpoint(.65);
        turns.result(owner,1,end,"周五",true,"unknown");
        tick("speak");
        tick("silent");
        tick("silent");
        assertEquals(List.of("final","reopen"),actions);
        tick("silent");
        turns.result(owner,2,end,"周五上午可以吗",true,"unknown");
        assertEquals(List.of("final","reopen","final","start 周五上午可以吗"),actions);
        assertTrue(events.contains("recovered_end"));
    }

    @Test void slowFinalStillRequiredAfterGateAndDisconnectClearsIt() {
        tick("taken","turn_start");
        endpoint(.7);
        int first=end;
        tick("silent");
        assertEquals(List.of("final"),actions);
        turns.result(owner,1,first,"几点了",true,"unknown");
        tick("taken","turn_start");
        endpoint(.05);
        turns.result(owner,1,end,"第二次",true,"unknown");
        turns.reset(end);
        for(int i=0;i<4;i++) tick("silent");
        assertEquals(List.of("final","start 几点了","final"),actions);
    }

    @Test void takenRequiresNearSpeechOpenedTurnAndMeaningfulAsr() {
        speaking=true;
        turns.voice(100);
        tick("taken","turn_start");
        turns.result(owner,1,440,"嗯",false,"unknown");
        turns.result(owner,2,460,"我想",false,"unknown");
        assertTrue(actions.isEmpty());
        turns.result(owner,3,480,"附近有地铁吗",false,"unknown");
        assertEquals(List.of("stop"),actions);
        assertTrue(events.contains("atd_taken"));
    }

    @Test void shortAsrWithoutFullTranscriptMustAlsoHaveFreshTaken() {
        speaking=true;
        turns.voice(100);
        tick("speak","turn_start");
        turns.shortHint(owner,"unknown",460,"这里能停车吗");
        assertTrue(speaking);
        tick("taken");
        assertEquals(List.of("stop"),actions);
        finish("这里能停车吗，怎么收费");
        assertEquals(List.of("stop","final","start 这里能停车吗，怎么收费"),actions);
    }

    @Test void shortAsrArrivingAfterTakenCanClaimAndStaleHintsCannot() {
        speaking=true;
        turns.voice(100);
        tick("taken","turn_start");
        turns.shortHint(owner+1,"request",400,"停下");
        turns.shortHint(owner,"unknown",460,"我想");
        assertTrue(speaking);
        turns.shortHint(owner,"unknown",480,"还有别的车吗");
        assertFalse(speaking);
    }

    @Test void incompleteShortRequestUnderNegativeVoteWaitsForExplicitCorrection() {
        speaking=true;
        turns.voice(100);
        tick("third_party");
        turns.shortHint(owner,"request",460,"我想");
        assertTrue(speaking);
        turns.shortHint(owner,"request",510,"我想改到周五");
        assertEquals(List.of("stop"),actions);
    }

    @Test void shortAndRegularAsrAgreeOnSideConversationEvenWithAStopWord() {
        speaking=true;
        turns.voice(100);
        tick("third_party","turn_start");
        turns.shortHint(owner,"request",400,"哥哥，等一下");
        turns.result(owner,1,470,"哥哥，等一下",false,"request");
        assertTrue(speaking);
        tick("turn_end","turn_end");
        turns.result(owner,2,end,"哥哥，等一下",true,"request");
        assertTrue(speaking);
        assertEquals(List.of("final"),actions);
    }

    @Test void incompleteFullAsrDoesNotBeatNegativeVoteAndExplicitStopStillWins() {
        speaking=true;
        turns.voice(100);
        tick("backchannel","turn_start");
        turns.result(owner,1,420,"我想",false,"request");
        assertTrue(speaking);
        turns.result(owner,2,500,"先停一下",false,"request");
        assertEquals(List.of("stop"),actions);
    }

    @Test void newQuestionAfterAckRequiresFreshTakenAndNewCoverage() {
        speaking=true;
        turns.voice(100);
        tick("backchannel");
        turns.shortHint(owner,"ack",360,"嗯");
        tick("taken","turn_start");
        turns.shortHint(owner,"unknown",320,"几点关门");
        assertTrue(speaking);
        turns.shortHint(owner,"unknown",680,"嗯，几点关门");
        assertEquals(List.of("stop"),actions);
    }

    @Test void futureShortAsrNeverCarriesOverIntoARealRequest() {
        speaking=true;
        turns.voice(100);
        input=320;
        tick("speak","turn_start");
        turns.shortHint(owner,"request",900,"打住");
        assertTrue(speaking);
        input=640;
        tick("taken");
        assertTrue(speaking);
    }

    @Test void negativeVoteAndMatchingChineseTranscriptKeepTheSamePlayback() {
        for (String token:List.of("backchannel","third_party")) {
            turns=new AtdTurns(this,true);
            events.clear();
            end=0;
            speaking=true;
            String words="backchannel".equals(token)?"嗯，我听着呢":"爸爸，把门关上";
            turns.voice(100);
            tick("speak","turn_start");
            turns.voice(400);
            turns.result(owner,1,400,words,false,"unknown");
            assertTrue(turns.deferPlayback(400,true));
            tick(token);
            assertFalse(turns.deferPlayback(660,true));
            turns.afterBreath(680);
            tick("turn_end","turn_end");
            turns.result(owner,2,end,words,true,"unknown");
            assertTrue(speaking);
            assertTrue(events.containsAll(List.of("atd_"+token,"playback_resumed","keep_speaking")));
            assertEquals(List.of("final"),actions);
            actions.clear();
        }
    }

    @Test void laterRequestOverridesAnApparentBackchannelAndAConflictingVote() {
        speaking=true;
        turns.voice(100);
        tick("backchannel");
        turns.result(owner,1,350,"嗯，我听着呢",false,"unknown");
        assertFalse(turns.deferPlayback(400,true));
        tick("third_party");
        turns.result(owner,2,650,"嗯，改到周四",false,"unknown");
        turns.hint(owner,"request",670);
        assertEquals(List.of("stop"),actions);
    }

    @Test void unrelatedSpeechCanRecoverFromOneIncorrectThirdPartyVote() {
        speaking=true;
        turns.voice(100);
        tick("speak","turn_start");
        tick("third_party");
        turns.result(owner,1,640,"门口有停车场吗",false,"unknown");
        tick("turn_end","turn_end");
        turns.result(owner,2,end,"门口有停车场吗",true,"unknown");
        assertEquals(List.of("final"),actions);
        tick("third_party"); // 定稿之后的旁话不可延长旧轮保护。
        assertEquals(List.of("final","stop","start 门口有停车场吗"),actions);
    }

    @Test void staleOrPriorPlaybackSignalsNeverAuthorizeEarlyInterruption() {
        speaking=true;
        turns.voice(100);
        input=1000;
        tick("taken","turn_start");
        turns.result(owner,1,460,"有停车场吗",false,"unknown");
        assertTrue(speaking);
        assertFalse(events.contains("atd_taken"));
        turns.reset(1000);
        tick("taken");
        tick("silent");
        input=1280;
        turns.voice(1240);
        tick("speak","turn_start");
        turns.result(owner,1,1600,"有停车场吗",false,"unknown");
        assertTrue(speaking);
    }

    @Test void disabledGatesRetainOriginalTiming() {
        turns=new AtdTurns(this,true,false,false);
        speaking=true;
        turns.voice(100);
        tick("taken","turn_start");
        turns.result(owner,1,460,"现在可以吗",false,"unknown");
        assertTrue(speaking);
        tick("third_party");
        assertFalse(speaking);
        endpoint(.01);
        turns.result(owner,2,end,"现在可以吗",true,"unknown");
        assertEquals(List.of("stop","final","start 现在可以吗"),actions);
        assertFalse(events.contains("eot_hold"));
    }

    private void beforeOpening(String shortText,String full,boolean enabled) {
        speaking=true;
        input=680;
        turns=new AtdTurns(this,true,true,true,true,enabled);
        turns.voice(120);
        turns.voice(680);
        turns.shortHint(owner,"unknown",620,shortText);
        turns.result(owner,1,580,full,false,"unknown");
    }

    @Test void corroboratedQuestionPausesWithoutClaimingFloorAndRecovers() {
        beforeOpening("那怎么。","那怎么？",true);
        assertTrue(turns.deferPlayback(680,true));
        assertTrue(actions.isEmpty());
        assertTrue(speaking);
        turns.voice(1000);
        assertTrue(turns.deferPlayback(1000,true));
        assertFalse(turns.deferPlayback(1020,true));
        assertFalse(turns.deferPlayback(1040,true));
        assertEquals(List.of("playback_paused","playback_resumed"),
                events.stream().filter(e->e.startsWith("playback_")).toList());
    }

    @Test void quietNegativeOrStaleEvidenceNeverClearsTheQueue() {
        beforeOpening("那怎么。","那怎么？",true);
        assertTrue(turns.deferPlayback(680,true));
        assertFalse(turns.deferPlayback(820,true));
        assertTrue(speaking);
        beforeOpening("那怎么。","那怎么？",true);
        turns.voice(960);
        assertFalse(turns.deferPlayback(960,true));
        beforeOpening("那怎么。","那怎么？",true);
        tick("silent");
        tick("third_party");
        assertFalse(turns.deferPlayback(680,true));
        assertTrue(speaking);
    }

    @Test void skipBackchannelsVocativesConflictsAndDisabledLatency() {
        for (String text:List.of("嗯嗯","我听着","小朋友我想问","妈妈你怎么啦","请您接着讲","that one")) {
            beforeOpening(text,text,true);
            assertFalse(turns.deferPlayback(680,true),text);
        }
        beforeOpening("那怎么","我问你",true);
        assertFalse(turns.deferPlayback(680,true));
        beforeOpening("那怎么","那怎么",false);
        assertFalse(turns.deferPlayback(680,true));
    }

    @Test void progressiveShortEvidenceCanOnlyPauseUntilActualTurnStart() {
        beforeOpening("哎我听","哎我记",true);
        assertFalse(turns.deferPlayback(680,true));
        turns.voice(860);
        input=860;
        turns.shortHint(owner,"unknown",840,"哎我听说");
        assertTrue(turns.deferPlayback(860,true));
        assertTrue(speaking);
        tick("silent");tick("silent");tick("taken","turn_start");
        assertEquals(List.of("stop"),actions);
        assertFalse(speaking);
    }

    @Test void missedTickAndBadPortsFailClosed() {
        end=320;
        assertThrows(IllegalStateException.class,()->tick("silent"));
        assertThrows(IllegalArgumentException.class,()->new AtdOptions(23,9090,true,"",.1));
        assertThrows(IllegalArgumentException.class,()->new AtdOptions(9120,9121,true,"",Double.NaN));
    }

    @Test void onsetNotifiesAfterThreeFramesAndRejectsEcho() {
        NearSpeech v=new NearSpeech();
        byte[] pcm=new byte[640];
        for(int i=0;i<320;i++) pcm[2*i+1]=(byte)(25*Math.sin(i*.4));
        v.transmitted(pcm);
        assertFalse(v.voiced(pcm,20,true));
        v.voiced(pcm,40,false);
        v.voiced(pcm,60,false);
        assertFalse(v.sustained());
        v.voiced(pcm,80,false);
        assertTrue(v.sustained());
    }

    private void followUpCandidate(boolean pause,boolean refresh,boolean confirmed) {
        turns=new AtdTurns(this,true,true,true,true,true,new AtdTurns.FollowUp(pause,refresh,confirmed));
        actions.clear();events.clear();
        end=0;input=0;muted=false;speaking=false;
    }

    private void beginPlayback(String word) {
        speaking=true;
        turns.voice(80);
        input=420;
        turns.voice(input);
        turns.shortHint(owner,"unknown",380,word);
    }

    @Test void speechAndFreshWordsCanOnlySuspendPlaybackUntilConfirmation() {
        followUpCandidate(true,false,false);
        beginPlayback("如果");
        assertFalse(turns.deferPlayback(420,true));
        tick("speak");
        assertTrue(turns.deferPlayback(420,true));
        assertTrue(actions.isEmpty());
        input=700;
        turns.voice(input);
        turns.result(owner,1,620,"如果手机",false,"unknown");
        tick("speak");
        turns.voice(900);
        assertTrue(turns.deferPlayback(900,true));
        assertTrue(actions.isEmpty());
        tick("taken","turn_start");
        assertEquals(List.of("stop"),actions);
        assertFalse(turns.deferPlayback(980,true));
        assertFalse(events.contains("playback_resumed"));
    }

    @Test void freshSpeechDuringPauseProtectsLastFrameBeforeNextAtdTick() {
        followUpCandidate(true,false,false);
        beginPlayback("还有其他");
        tick("speak");
        turns.voice(460);
        assertTrue(turns.deferPlayback(460,true));
        input=720;
        turns.voice(input);
        tick("speak");
        turns.shortHint(owner,"unknown",680,"还有其他办法");
        assertTrue(turns.deferPlayback(720,true));
        turns.voice(1060);
        assertTrue(turns.deferPlayback(1060,true));
        tick("taken","turn_start");
        turns.result(owner,1,960,"还有其他办法吗？",false,"unknown");
        assertFalse(events.contains("playback_resumed"));
        assertEquals(List.of("stop"),actions);
    }

    @Test void delayedTurnStartWithContinuedWordsNeverReplaysOneFrameOrClearsEarly() {
        followUpCandidate(true,false,false);
        beginPlayback("如果");
        tick("speak");
        assertTrue(turns.deferPlayback(420,true));
        input=880;
        turns.voice(input);
        turns.shortHint(owner,"unknown",820,"如果手机");
        assertTrue(turns.deferPlayback(880,true));
        input=1240;
        turns.voice(input);
        turns.shortHint(owner,"unknown",1180,"如果手机没电了");
        assertTrue(turns.deferPlayback(1240,true));
        input=1560;turns.voice(input);
        turns.result(owner,1,580,"如果手机",false,"unknown");
        assertTrue(turns.deferPlayback(input,true));
        assertTrue(actions.isEmpty());
        tick("speak");
        tick("taken","turn_start");
        assertEquals(List.of("stop"),actions);
        assertFalse(events.contains("playback_resumed"));
    }

    @Test void lateDetectorCannotExtendSilenceFromRepeatedOrUnrelatedText() {
        for (String text:List.of("如果","妈妈你先","还有什么","")) {
            followUpCandidate(true,false,false);
            beginPlayback("如果");
            tick("speak");
            assertTrue(turns.deferPlayback(420,true));
            input=900;turns.voice(input);
            turns.shortHint(owner,"unknown",840,text);
            assertFalse(turns.deferPlayback(900,true),text);
            assertTrue(actions.isEmpty());
        }
        followUpCandidate(true,false,false);
        beginPlayback("如果");
        tick("speak");
        assertTrue(turns.deferPlayback(420,true));
        String text="如果手机";
        for (int now=820;now<1860;now+=200) {
            input=now;turns.voice(now);
            turns.shortHint(owner,"unknown",now-20,text+="还");
            assertTrue(turns.deferPlayback(now,true));
        }
        turns.voice(1860);
        assertFalse(turns.deferPlayback(1860,true));
        assertTrue(actions.isEmpty());
    }

    @Test void provisionalPauseExpiresOnceOrResumesOnNegativeEvidence() {
        for (var negative:List.of("third_party","backchannel","silent","timeout","aside")) {
            followUpCandidate(true,false,false);
            beginPlayback("还有其他");
            tick("speak");
            assertTrue(turns.deferPlayback(420,true));
            input=680;turns.voice(input);
            if ("aside".equals(negative)) turns.shortHint(owner,"aside",640,"妈妈你先说");
            else if ("timeout".equals(negative)) {
                tick("speak");
                turns.shortHint(owner,"unknown",660,"还有其他做法");
                turns.voice(900);
                assertTrue(turns.deferPlayback(900,true));
                turns.voice(1220);
                assertFalse(turns.deferPlayback(1220,true));
            } else {
                tick(negative);
                if ("silent".equals(negative)) assertFalse(turns.deferPlayback(820,true));
            }
            assertFalse(turns.deferPlayback(1300,true));
            assertEquals(List.of("playback_paused","playback_resumed"),
                    events.stream().filter(e->e.startsWith("playback_")).toList());
            assertTrue(actions.isEmpty());
        }
    }

    @Test void noProvisionalPauseOnVocalizationAloneOrStaleAndSocialWords() {
        for (String word:List.of("","哦","哦哦","确实","对的","我在听","你继续","妈妈你","请您接着说","爸爸","小朋","小朋友","老王","老师","宝贝","阿姨","嗯嗯","还有","ha ha")) {
            followUpCandidate(true,false,false);
            beginPlayback(word);
            tick("speak");
            assertFalse(turns.deferPlayback(420,true),word);
            assertTrue(actions.isEmpty());
        }
        followUpCandidate(false,false,false);
        beginPlayback("那换种");
        tick("speak");
        assertFalse(turns.deferPlayback(420,true));
        followUpCandidate(true,false,false);
        beginPlayback("可以帮我");
        tick("speak");
        turns.voice(820);
        assertFalse(turns.deferPlayback(820,true));
        tick("speak");
        assertFalse(turns.deferPlayback(820,true));
        assertTrue(actions.isEmpty());
    }

    @Test void localPreviewWillNotUseAQuestionMissingMoreThanTwoFrames() {
        turns=new AtdTurns(this,true,true,true,true,true,new AtdTurns.FollowUp(false,false,true,true,true));
        turns.voice(80);tick("taken","turn_start");turns.voice(580);
        turns.result(owner,1,520,"还有机会吗？",false,"unknown");
        input=640;turns.quietQuestion(input,true);
        assertEquals(List.of("check"),actions);
        input=760;turns.result(owner,2,640,"还有机会改进吗？",false,"unknown");
        assertEquals("draft 还有机会改进吗？",actions.get(actions.size()-1));
        turns.voice(800);
        assertEquals("withdraw",actions.get(actions.size()-1));
    }

    @Test void localPreviewNeverCommitsAnUnconfirmedOrRevisedTail() {
        for (String text:List.of("还可以坐船吗？","转账三十元吗？","改为星期五吗？","那我想说","还有别的活动")) {
            followUpCandidate(false,false,false);
            turns=new AtdTurns(this,true,true,true,true,true,new AtdTurns.FollowUp(false,false,true,true,true));
            turns.voice(80);tick("taken","turn_start");turns.voice(580);
            turns.result(owner,1,540,text,false,"unknown");
            input=620;turns.quietQuestion(input,true);
            if (text.equals("还可以坐船吗？")) {
                assertEquals(List.of("check","draft "+text),actions);
                turns.result(owner,2,620,"还可以坐船吗？我想带上孩子。",false,"unknown");
                assertEquals(List.of("check","draft "+text,"withdraw"),actions);
                turns.voice(660);
                assertFalse(actions.stream().anyMatch(a->a.startsWith("commit")));
            } else assertFalse(actions.stream().anyMatch(a->a.startsWith("draft")),text);
        }
    }

    @Test void fastTailStillRequiresNewCoverageAndExactFinal() {
        turns=new AtdTurns(this,true,true,true,true,true,new AtdTurns.FollowUp(false,false,false,true));
        turns.voice(80);tick("taken","turn_start");turns.voice(580);
        turns.result(owner,1,520,"公交车",false,"unknown");
        input=600;turns.quietQuestion(input,true);
        assertTrue(actions.isEmpty());
        input=620;turns.quietQuestion(input,true);
        input=720;turns.result(owner,2,620,"公交车更方便吗？",false,"unknown");
        assertEquals(List.of("check","check"),actions);
        turns.result(owner,3,620,"公交车更方便吗？",false,"unknown");
        assertEquals(2,actions.size());
        turns.result(owner,4,720,"公交车更方便吗？",false,"unknown");
        assertEquals("draft 公交车更方便吗？",actions.get(2));
        turns.voice(800);
        assertEquals("withdraw",actions.get(3));
        assertTrue(actions.stream().noneMatch(a->a.startsWith("commit")));
    }

    @Test void earlierTailRefreshChecksNewCoverageOnceAndResumedSpeechWithdrawsIt() {
        followUpCandidate(false,true,false);
        turns.voice(80);tick("taken","turn_start");turns.voice(580);
        turns.result(owner,1,540,"还有别的做",false,"unknown");
        turns.quietQuestion(620,true);
        assertTrue(actions.isEmpty());
        turns.quietQuestion(640,true);
        String text="还有别的做法吗？";
        turns.result(owner,2,640,text,false,"unknown");
        turns.result(owner,3,640,text,false,"unknown");
        turns.quietQuestion(680,true);
        assertEquals(List.of("check"),actions);
        turns.quietQuestion(740,true);turns.quietQuestion(760,true);
        assertEquals(List.of("check","check"),actions);
        turns.result(owner,4,740,text,false,"unknown");
        turns.quietQuestion(780,true);
        assertEquals(List.of("check","check","draft "+text),actions);
        turns.voice(800);
        assertEquals("withdraw",actions.get(3));
        turns.result(owner,5,740,text,true,"unknown");
        assertTrue(events.contains("stale_final"));
        assertEquals(4,actions.size());
    }

    @Test void noEarlierDraftWithFieldsRiskWeakOrUnfinishedTail() {
        for (String text:List.of("改为星期五吗？","要转账给我吗？","帮我确认办理吗？","我的订单号码是十一吗？","那好吧然后","时间是三点吗？")) {
            followUpCandidate(false,true,true);
            turns.voice(80);tick("taken","turn_start");turns.voice(580);
            turns.result(owner,1,560,text,false,"unknown");
            turns.result(owner,2,600,text,false,"unknown");
            turns.quietQuestion(660,true);
            assertTrue(actions.isEmpty(),text);
        }
    }

    private void reachConfirmation(boolean enabled,double confidence,String result) {
        followUpCandidate(false,true,enabled);
        String text="这样安排可行吗？";
        turns.voice(80);tick("taken","turn_start");turns.voice(580);
        turns.result(owner,1,560,text,false,"unknown");
        turns.result(owner,2,620,text,false,"unknown");
        turns.quietQuestion(680,true);
        assertEquals(List.of("draft "+text),actions);
        tick("silent");tick("silent");tick("silent");
        var t=JSON.createObjectNode().put("token","turn_end").put("end_ms",end+=320).put("p_eot",confidence);
        t.putArray("events").addObject().put("type","turn_end");
        input=end+80;
        turns.tick(t);
        assertEquals(List.of("draft "+text,"final"),actions);
        turns.result(owner,3,end,result,true,"unknown");
    }

    @Test void onlyStandaloneStopCommandsCanSilenceTheNextReply() {
        for (String text:List.of("等一下，先别讲。","请稍等一下！打住！","请先停一停","先别讲了")) {
            assertEquals(TurnIntent.PAUSE,TurnIntent.of(text,false),text);
            followUpCandidate(true,true,true);
            prepare(text);
            finish(text);
            assertEquals(List.of("check","final","wait"),actions);
        }
        for (String text:List.of("等一下再查我的订单","请暂停订阅","打住，我问另外一件事","请先别讲结果，解释原因",
                "蜻蜓","蜻蜓一下能飞多远？","我想买蜻蜓","等我一下再继续","妈妈，你把杯子给我")) {
            assertNotEquals(TurnIntent.PAUSE,TurnIntent.of(text,true),text);
            assertFalse(TurnIntent.waitAfterYield(text),text);
        }
    }

    @Test void ambiguousPauseCanOnlyKeepAnAlreadyYieldedCallQuiet() {
        for (String text:List.of("请听一下。","蜻蜓一下。","小张，等我一下。")) {
            assertFalse(TurnIntent.requestsFloor(text));
            followUpCandidate(true,true,true);
            speaking=true;
            turns.voice(80);
            tick("speak","turn_start");
            turns.voice(660);
            turns.result(owner,1,640,text,false,"unknown");
            assertEquals(List.of("stop"),actions);
            tick("eager","eager");
            turns.result(owner,2,960,text,false,"unknown");
            tick("silent");
            finish(text);
            assertEquals(List.of("stop","check","final","wait"),actions);
            turns.voice(end+220);tick("speak","turn_start");
            finish("那蜻蜓究竟吃什么？");
            assertEquals("start 那蜻蜓究竟吃什么？",actions.get(actions.size()-1));
        }
        followUpCandidate(true,true,true);
        turns.voice(80);tick("speak","turn_start");finish("蜻蜓一下。");
        assertEquals(List.of("final","start 蜻蜓一下。"),actions);
    }

    @Test void onlyAnExactFinalWithModerateConfidenceCanRemoveTheExtraTick() {
        String text="这样安排可行吗？";
        reachConfirmation(true,.78,text);
        assertEquals(List.of("draft "+text,"final","reuse "+text),actions);
        tick("silent");
        assertEquals(3,actions.size());
        reachConfirmation(false,.78,text);
        assertFalse(events.contains("eot_release"));
        tick("silent");assertTrue(events.contains("eot_release"));
        reachConfirmation(true,.48,text);
        assertFalse(events.contains("eot_release"));
        reachConfirmation(true,.78,"这样安排真的可行吗？");
        assertFalse(events.contains("eot_release"));
        assertEquals("withdraw",actions.get(actions.size()-1));
    }
}
