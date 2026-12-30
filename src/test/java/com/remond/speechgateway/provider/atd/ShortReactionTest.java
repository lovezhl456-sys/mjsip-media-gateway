package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 短附和、复述和带新问题的应声，按音频覆盖位置检验迟到证据。 */
class ShortReactionTest extends OverlapCallFixture {
    @Test void lateRecognitionOfTheSameSyllablesDoesNotUndoTwoAcknowledgements() {
        for (String text:List.of("请我在听呢。","我听不清。","请再说一遍","先停一下","请我在听呢？")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,220,960);
            for (int n:List.of(1020,1140)) {
                String statement="好，我在听呢。";
                String type=f.resolve("unknown",statement,n,n+100);
                f.transcript(type,n,false,statement,n+100);
                f.hint(type,n);
            }
            assertTrue(f.protectedSpeech());
            boolean accepted=f.shortAsr(text,1500,1560);
            assertEquals(!text.equals("请我在听呢。"),accepted,text);
            if (!accepted) {
                assertFalse(f.shouldTake(true,"好，我在听呢。",1500,1560));
                voice(f,1600,1700);
                assertTrue(f.shortAsr(text,1720,1780));
            }
        }
    }

    @Test void partialListeningFormulaDoesNotInterruptButItsObjectionDoes() {
        for (String end:List.of("好，我听着呢。","行，我在听着。","请我听一遍原音。","我听不清楚。","我听着不对。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,220,1100);
            f.transcript("unknown",960,false,"请我听着。",1050);
            f.observe("taken",1080,1160,"请我听着。");
            assertFalse(f.shouldTake(true,"请我听着。",1080,1160));
            String type=f.resolve("unknown",end,1210,1300);
            f.transcript(type,1210,true,end,1300);
            f.hint(type,1210);
            assertEquals(end.startsWith("请") || end.contains("不"),f.shouldTake(true,end,1210,1300),end);
        }
    }

    @Test void anExplicitClarificationTakesOverEvenAfterPositiveFeedback() {
        for (String end:List.of("是的，我的意思是费用可以再少点嘛。","好的，我是想问能快一点嘛。","我明白，我的意思是换成下午。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,220,2200);
            f.hint("ack",440);
            String type=f.resolve("unknown",end,2200,2300);
            f.transcript(type,2200,true,end,2300);
            f.hint(type,2200);
            assertTrue(f.shouldTake(true,end,2200,2300),end);
        }
    }

    @Test void aDetectorVoteCannotEraseAnAudibleAnswerBeforeTheShortReactionIsComplete() {
        for (String answer:List.of("你是的。","您对的。","您好的。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,7020,7680);
            String start=answer.substring(0,2);
            f.transcript("unknown",7380,false,start,7480);
            f.shortAsr(answer,7640,7680);
            f.observe("taken",7680,7780,start);
            assertFalse(f.shouldTake(true,start,7680,7780),start);
            assertFalse(f.protectedSpeech());
            f.transcript("unknown",7680,false,answer,7800);
            assertFalse(f.shouldTake(true,answer,7680,7800));
            f.transcript("unknown",7800,false,answer,7840);
            assertFalse(f.shouldTake(true,answer,8000,8120));
            assertFalse(f.protectedSpeech());
            f.transcript("unknown",8640,true,answer,8780);
            assertTrue(f.protectedSpeech());
            assertFalse(f.shouldTake(true,answer,8640,8780));
        }
    }

    @Test void aRealQuestionObjectionOrLongVoiceInvalidatesTheBriefProtection() {
        for (String answer:List.of("你是谁？","你是的？","你是的，不对，我要先问地址。","您对这个怎么看？","别继续了。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,720);
            f.transcript("unknown",420,false,"你是",500);
            f.shortAsr("你是的",680,740);
            f.observe("taken",720,780,"你是");
            assertFalse(f.shouldTake(true,"你是",720,780));
            f.transcript("unknown",740,false,answer,800);
            assertTrue(f.shouldTake(true,answer,740,800),answer);
        }
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,720);
        f.transcript("unknown",420,false,"你是",540);
        f.observe("taken",720,780,"你是");
        assertFalse(f.shouldTake(true,"你是",720,780));
        assertTrue(f.shouldTake(true,"你是",720,900));
        f.transcript("unknown",760,false,"你是的。",920);
        voice(f,760,1180);
        assertTrue(f.shouldTake(true,"你是的。",1180,1200));
        var legacy=new OverlapFloor(this,true,true,false,true,false);
        legacy.begin(true);
        voice(legacy,60,720);
        legacy.transcript("unknown",720,false,"您好的。",780);
        assertTrue(legacy.shouldTake(true,"您好的。",720,800));
    }

    @Test void anAudibleAnswerSurvivesANoisyAcknowledgementOnlyWithCompleteEvidence() {
        speaking=true;
        for (var words:List.of("您对的。","你是的。","你是的？","你是做什么的？","你是的，不对，我要换个时间。")) {
            var floor=new OverlapFloor(this,true,true,false,true,true);
            floor.begin(true);
            voice(floor,60,660);
            floor.transcript("unknown",580,false,"你是的。",680);
            assertFalse(floor.protectedSpeech());
            floor.transcript("unknown",1540,true,words,1700);
            assertEquals(List.of("您对的。","你是的。").contains(words),floor.protectedSpeech(),words);
        }
        var floor=new OverlapFloor(this,true,true,false,true,true);
        floor.begin(true);
        voice(floor,60,1260);
        floor.transcript("unknown",1540,true,"你是的。",1700);
        assertFalse(floor.protectedSpeech());
    }

    @Test void aSelfReportStillWaitingForTheMainTranscriptDoesNotSplitAnAudibleWord() {
        for (String last:List.of("号，我记性。","哦，我听着。","请帮我记下。","我想换时间。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,80,820);
            String fragment="c'est";
            f.transcript("unknown",500,false,fragment,580);
            f.shortAsr("好，我听。",540,580);
            f.shortAsr(last,760,820);
            assertEquals(last.startsWith("请") || last.startsWith("我想"), block(f,820,fragment),last);
        }
    }

    @Test void aFirstPersonCompletedListeningResponseIsNotAnotherRequest() {
        for (String text:List.of("好，我记住了。","我听明白了。","嗯嗯，我已经写下来了。","行，我记好了！","哦，我听懂了。")) {
            var f=begin();
            assertEquals("ack",f.resolve("unknown",text,960,960),text);
            f.hint("ack",960);
            f.resolve("unknown",text+"不过要换成四人，怎么调整？",1600,1600);
            assertFalse(f.protectedSpeech(),text);
        }
        for (String text:List.of("我记得是下周。","我懂了吗？","我没听明白。","帮我记下。","我记下了，时间不对。","我刚才说的你记住了吗？"))
            assertNotEquals("ack",begin().resolve("unknown",text,960,960),text);
    }

    @Test void anUnfinishedResponseOnlyDelaysTheClearAndCannotHideACorrection() {
        for (String stem:List.of("好，我记","嗯，我已经写下","行，我听懂")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,960);
            f.transcript("unknown",940,false,stem,950);
            assertFalse(f.protectedSpeech());
            assertFalse(f.shouldTake(true,stem,960,980),stem);
            assertTrue(f.shouldTake(true,stem+"错了，改一下。",1020,1080),stem);
            assertTrue(f.shouldTake(true,stem,1820,1840),stem);
        }
    }

    @Test void letTheNextMainWindowResolveACompletedResponseAcrossScripts() {
        for (String word:List.of("行，我记下","嗯，我已经写夏","好，我听董")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,960);
            String previous="c'est";
            f.transcript("unknown",480,false,previous,580);
            assertTrue(f.shortAsr(word.substring(0,word.length()-1),560,640));
            assertTrue(f.shortAsr(word,780,880));
            f.observe("taken",920,940,previous);
            assertFalse(f.protectedSpeech());
            assertFalse(f.shouldTake(true,previous,920,940),word);
            assertTrue(f.shouldTake(true,"我还要问一件事。",1020,1080));
            assertTrue(f.shouldTake(true,previous,1380,1480));
        }
    }

    @Test void aProvisionalSelfReportMayVaryButCannotTakeAPermanentHold() {
        for (String fragment:List.of("哦，我记性。","行，我听着。","号，我抄下。","好，我写好。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,980);
            f.transcript("unknown",480,false,"khấu hoạch",550);
            f.shortAsr("好，我听。",540,610);
            f.shortAsr(fragment,760,840);
            f.observe("taken",900,980,"khấu hoạch");
            assertFalse(f.shouldTake(true,"khấu hoạch",900,980),fragment);
            assertFalse(f.protectedSpeech());
            assertTrue(f.shouldTake(true,"我想问一下",960,1020));
            assertTrue(f.shouldTake(true,"khấu hoạch",1200,1280));
        }
    }

    @Test void aContinuingCorrectionDoesNotGainAMemoryAcknowledgementVote() {
        for (String word:List.of("好我记错","好，我记吗","好，我记谁","好，我记？","好我记不","好，我记漏","好我记没","好我记改","好我记但是","帮我记下","让我抄下","你给我写下")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,960);
            f.transcript("unknown",480,false,"okay",580);
            f.shortAsr("好，我记",560,620);
            f.shortAsr(word,780,860);
            f.observe("taken",920,940,"okay");
            assertTrue(f.shouldTake(true,"okay",920,940),word);
        }
    }

    @Test void onlyPairedBriefReactionsAreProtectedAndRevisionsRemainAuthoritative() {
        for (var words:List.of(List.of("我这样啊。","我这样啊。"),List.of("那我再听。","能我在听。"),
                List.of("有我在听","嗯我在听"),List.of("我那样呀","哦那样呀"),
                List.of("我这样啊","我这样"),List.of("那我再听","能我在"))) {
            var f=begin();
            voice(f,60,800);
            String main=words.get(0), brief=words.get(1);
            assertEquals("unknown",f.resolve("unknown",main,780,900));
            assertTrue(f.shortAsr(brief,740,900));
            String type=f.resolve("unknown",main,780,900);
            assertEquals("ack",type);
            f.transcript(type,780,false,main,900);
            f.hint(type,780);
            assertFalse(f.shouldTake(true,main,960,960));
            assertFalse(f.confirmedProtection());
            assertEquals("unknown",f.resolve("unknown","不这样啊！",1100,1200));
            assertTrue(f.shouldTake(true,"不这样啊！",1100,1200));
        }
        for (String words:List.of("不这样啊","我这样啊？","那我再听一次","我这样做对吗","我不再听")) {
            var f=begin();
            voice(f,60,800);
            assertTrue(f.shortAsr(words,740,900));
            assertNotEquals("ack",f.resolve("unknown",words,780,900));
        }
    }

    @Test void lateShortRecognitionCanProtectOnlyAShortAudibleReaction() {
        for (String reason:List.of("agree","long","stale","request","conflict","beforeStart")) {
            speaking=!reason.equals("beforeStart");
            var f=begin();
            voice(f,60,reason.equals("long") ? 1080 : 840);
            f.transcript("unknown",reason.equals("stale") ? 400 : 780,false,"我这样",900);
            String brief=reason.equals("conflict") ? "我那样啊" : "我这样啊";
            boolean accepted=f.shortAsr(brief,880,1080);
            if (reason.equals("beforeStart")) {
                assertFalse(accepted);
                continue;
            }
            assertTrue(accepted);
            String type=reason.equals("request") ? "request" : "unknown";
            assertEquals(reason.equals("agree"),"ack".equals(f.resolveShort(type,brief,880,1080)),reason);
        }
    }

    // 采用 G.711 的 20 ms 输入时钟和实际覆盖。除首个短稿外，短稿回调时刻是模拟值。
    private AtdTurns reactionTimeline(String secondShort,String thirdShort,int arrival,String main) {
        return reactionTimeline(secondShort,thirdShort,arrival,main,7120);
    }

    private AtdTurns reactionTimeline(String secondShort,String thirdShort,int arrival,String main,int mainArrival) {
        var t=duringReply();
        for (int end=320;end<=6080;end+=320) tick(t,end,"silent");
        for (int at=6260;at<=Math.max(mainArrival,7140);at+=20) {
            now=at;
            if (at<=6960) t.voice(at);
            if (at==6400 || at==6720) tick(t,at,"silent");
            if (at==6560) t.shortHint(owner,"unknown",6480,"我去。");
            if (at==6720) t.result(owner,1,6620,"我这样。",false,"unknown");
            if (at==6740) t.shortHint(owner,ReplyPolicy.intent(secondShort),6660,secondShort);
            if (at==mainArrival) t.result(owner,2,6980,main,false,ReplyPolicy.intent(main));
            if (at==arrival) t.shortHint(owner,ReplyPolicy.intent(thirdShort),6880,thirdShort);
            if (mainArrival>7120 && at==7120) tick(t,7040,"taken","turn_start");
            boolean held=t.deferPlayback(at,true);
            if (at>=7120 && at<mainArrival) {
                assertTrue(speaking,"新主稿到达前旧答已被撤销");
                assertTrue(held,"复核时不应送出旧帧");
            }
        }
        if (mainArrival<=7120) tick(t,7040,"taken","turn_start");
        return t;
    }

    @Test void reactionAtTheEndOfTheDetectorTickNeedsIndependentCoverage() {
        reactionTimeline("我这样。","我这样。",6940,"我这样啊。");
        assertTrue(speaking);
        reactionTimeline("我这样。","我这样。",7120,"我这样啊。");
        assertTrue(speaking);
        reactionTimeline("我这","我这样。",7120,"我这样啊。");
        assertFalse(speaking);
        reactionTimeline("我这","我这样。",6940,"我这样啊。");
        assertTrue(speaking);
        reactionTimeline("我这样。","我这样。",6940,"不这样啊。");
        assertFalse(speaking);
    }

    @Test void anOlderShortHomophoneCannotOverrideTheLaterCompleteReactionOrObjection() {
        var t=reactionTimeline("我这样。","我这样爱。",6940,"我这样啊。");
        assertTrue(speaking);
        assertTrue(t.protectedPlayback());
        now=7160;
        t.result(owner,3,7160,"我这样啊。",false,"unknown");
        tick(t,7360,"eager","eager");
        tick(t,7680,"silent");
        tick(t,8000,"turn_end","turn_end");
        t.result(owner,4,8000,"我这样啊。",true,"unknown");
        assertTrue(speaking);
        assertTrue(events.contains("window_end"));
        assertFalse(events.contains("commit"));
        for (String words:List.of("我这样爱。","我这样啊？","不这样啊！","我这样不对。","我这样爱听什么？")) {
            reactionTimeline("我这样。","我这样爱。",6940,words);
            assertFalse(speaking,words);
        }
        reactionTimeline("我这。","我这样爱。",6940,"我这样啊。");
        assertFalse(speaking);
        reactionTimeline("我这样。","我这样做。",6940,"我这样啊。");
        assertFalse(speaking);
    }

    @Test void takenCanPrecedeTheMainResultByOneToFiveFrames() {
        for (int delay=20;delay<=100;delay+=20) {
            var t=reactionTimeline("我这样。","我这样爱。",6920,"我这样啊。",7120+delay);
            assertTrue(speaking);
            assertTrue(t.protectedPlayback());
            assertEquals(1,Collections.frequency(events,"playback_resumed"));
            assertFalse(events.contains("floor_taken"));
        }
        for (String words:List.of("不这样啊","我这样做对吗","我这样爱听什么","请停一下","我这样爱")) {
            reactionTimeline("我这样。","我这样爱。",6920,words,7160);
            assertFalse(speaking,words);
            assertEquals(1,Collections.frequency(events,"floor_taken"));
            assertFalse(events.contains("playback_resumed"));
        }
    }

    @Test void aDisputedTrailingSyllableCanWaitOnlyWhileTheShortAndMainPrefixAgree() {
        for (var variant:List.of("reaction","newWord","newMain","take","expired","one","question")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,100,780);
            var prefix="我那样";
            String main=variant.equals("newMain") ? "我需要" : prefix;
            f.transcript("unknown",460,false,main,580);
            if (!variant.equals("one")) assertTrue(f.shortAsr(prefix,500,580));
            String next=prefix+switch(variant) {
                case "newWord" -> "行不行？";
                case "question" -> "哎？";
                default -> "哎。";
            };
            assertTrue(f.shortAsr(next,720,780));
            int at=variant.equals("expired") ? 980 : 800;
            voice(f,800,at);
            if (variant.equals("take") || variant.equals("expired")) {
                f.observe(variant.equals("take") ? "taken" : "speak",780,at,main);
            }
            assertEquals(!variant.equals("reaction"),block(f,at,main),variant);
            if (variant.equals("reaction")) {
                voice(f,820,860);
                assertTrue(f.shortAsr("我那样不行。",820,860));
                assertTrue(block(f,860,main));
            }
            f.dismiss(at+200);
        }
    }

    @Test void catchUpExpiresOnceAndOnlyForARecentMatchingReactionPrefix() {
        for (String main:List.of("我这样","我这样？","我这样做","需要查","我不这样")) {
            var f=begin();
            voice(f,6260,6960);
            f.shortAsr("我这样",6660,6700);
            f.transcript("unknown",6620,false,main,6740);
            f.shortAsr("我这样爱",6880,6920);
            f.observe("taken",7040,7120,main);
            boolean matched="我这样".equals(main);
            assertEquals(!matched,f.shouldTake(true,main,7040,7120),main);
            assertEquals(!matched,f.shouldTake(true,main,7040,7220),main);
            assertTrue(f.shouldTake(true,main,7040,7240),main);
            assertTrue(f.shouldTake(true,main,7040,7260),main);
        }
    }

    @Test void aLateShortDraftCannotHoldPlaybackOrOutvoteAnExplicitStop() {
        for (String reason:List.of("timeout","stale","stop")) {
            var f=begin();
            voice(f,6260,6960);
            f.shortAsr("我这样",6660,6700);
            f.transcript("unknown",6620,false,"我这样",6740);
            f.shortAsr("我这样爱",6880,6920);
            assertTrue(block(f,6960,"我这样"));
            int arrival=reason.equals("stale") ? 7220 : 7120;
            f.observe("taken",7040,arrival,"我这样");
            if (reason.equals("stale")) {
                assertTrue(f.shouldTake(true,"我这样",7040,arrival));
                continue;
            }
            assertFalse(f.shouldTake(true,"我这样",7040,arrival));
            if (reason.equals("stop")) {
                f.hint("request",7120);
                assertTrue(f.shouldTake(true,"停一下",7120,7140));
                continue;
            }
            assertTrue(block(f,7220,"我这样"));
            assertFalse(block(f,7240,"我这样"));
            assertTrue(f.shouldTake(true,"我这样",7040,7240));
            assertEquals(1,Collections.frequency(events,"playback_resumed"));
        }
    }
}
