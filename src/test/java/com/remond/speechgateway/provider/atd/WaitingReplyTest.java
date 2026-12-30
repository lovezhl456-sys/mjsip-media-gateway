package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 独立提示、正式回答尚未开口和交还发言权的相互影响。 */
class WaitingReplyTest extends OverlapCallFixture {
    @Test void onlyAStableTwoSourcePromptCanReleaseTheBodyAndResumedSpeechRevokesIt() {
        for (boolean resume:List.of(true,false)) {
            var floor=new OverlapFloor(this,true,true,false,true,true);
            speaking=false;
            floor.begin(true);
            voice(floor,120,520);
            assertTrue(floor.block(600,520,false,true,"",500));
            assertTrue(floor.addressed(640,"mō"));
            floor.transcript("ack",640,false,"mō",740);
            floor.hint("ack",640);
            assertFalse(floor.resumeWaitingBody(1180,520,1010,false));
            assertFalse(floor.resumeWaitingBody(1080,520,1010,true));
            assertFalse(floor.resumeWaitingBody(1180,520,600,true));
            assertTrue(floor.resumeWaitingBody(1180,520,1010,true));
            assertTrue(events.contains("pending_ready"));
            speaking=true;
            assertFalse(floor.block(1200,520,true,true,"mō",1010));
            if (resume) {
                floor.voice(1220);
                assertFalse(floor.protectedSpeech());
                assertFalse(floor.addressed(1260,"mō"));
            } else {
                assertTrue(floor.addressed(1260,"mō"));
                floor.transcript("unknown",1360,true,"多少钱？",1380);
                assertFalse(floor.protectedSpeech());
            }
        }
    }

    @Test void endingTheCueCannotTurnAnUnfinishedBackchannelIntoASecondRequest() {
        for (boolean drained:List.of(false,true)) {
            speaking=onlyCue=true;
            var floor=new OverlapFloor(this,true,true,false,true,true);
            floor.begin(true);
            voice(floor,60,640);
            speaking=!drained;
            floor.transcript("unknown",420,false,"您",670);
            assertFalse(floor.shouldTake(true,"您",680,720));
            floor.transcript("unknown",720,false,"您对的。",750);
            assertFalse(floor.shouldTake(true,"您对的。",800,840));
            floor.transcript("unknown",1300,true,"您对的。",1400);
            assertTrue(floor.protectedSpeech());
            assertFalse(floor.shouldTake(true,"您对的。",1300,1400));
        }
    }

    @Test void aNewRequestAfterAnIntroductoryCueCanStillTakeOver() {
        speaking=onlyCue=true;
        var floor=new OverlapFloor(this,true,true,false,true,true);
        floor.begin(true);
        voice(floor,60,640);
        speaking=false;
        floor.transcript("unknown",720,false,"你是的。",750);
        assertFalse(floor.shouldTake(true,"你是的。",800,840));
        voice(floor,820,1300);
        floor.transcript("unknown",1340,false,"嗯是的，不过我想换另外一个方案。",1420);
        assertTrue(floor.shouldTake(true,"嗯是的，不过我想换另外一个方案。",1400,1440));
    }

    @Test void lateReplySurvivesOnlyAnAcknowledgementConfirmedByTheFinalTranscript() {
        speaking=false;
        for (var words:List.of("你是的。","你是的？","你是做什么的？","是的，我要换时间。")) {
            var floor=new OverlapFloor(this,true,true,false,true,true);
            floor.begin(true);
            voice(floor,60,700);
            floor.transcript("unknown",420,false,"你是",900);
            assertFalse(floor.shouldTake(true,"你是",840,900));
            floor.transcript("unknown",780,false,"你是的。",940);
            assertFalse(floor.shouldTake(true,"你是的。",840,950));
            assertTrue(floor.block(960,700,false,true,"你是的。",840));
            floor.transcript("unknown",1440,true,words,1520);
            assertEquals(!words.equals("你是的。"),floor.shouldTake(true,words,1440,1520),words);
        }
        var stop=new OverlapFloor(this,true,true,false,true,true);
        stop.begin(true);
        voice(stop,60,300);
        stop.hint("request",300);
        assertTrue(stop.shouldTake(false,"先停一下",300,320));
    }

    @Test void onlyAStableCompleteResponseReleasesAnUnheardBodyAfterQuietAndDetectorCoverage() {
        for (String line:List.of("嗯，好的。","您对的。","嗯，是的。","你是的。","您明白了。",
                "嗯。","对。","您对的？","您对","你是的，我想打听件事。","好，不过再等等。","嗯，没听清。")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,120,760);
            String type=wait.resolve(ReplyPolicy.intent(line),line,840,920);
            wait.transcript(type,840,false,line,920);
            wait.hint(type,840);
            assertFalse(wait.resumeWaitingBody(1400,760,1280,false));
            assertFalse(wait.resumeWaitingBody(1399,760,1280,true));
            assertFalse(wait.resumeWaitingBody(1400,760,960,true));
            assertFalse(wait.resumeWaitingBody(1600,900,1280,true));
            boolean canPlay=List.of("嗯，好的。","您对的。","嗯，是的。","你是的。","您明白了。").contains(line);
            assertEquals(canPlay,wait.resumeWaitingBody(1400,760,1280,true),line);
            assertTrue(wait.active());
            if (canPlay) {
                speaking=true;
                assertFalse(wait.block(1420,760,true,true,line,1280));
                voice(wait,1460,1880);
                String objection="不是，我具体问的是另外一类问题。";
                String changed=wait.resolve("request",objection,1920,2020);
                wait.transcript(changed,1920,false,objection,2020);
                wait.hint(changed,1920);
                assertTrue(wait.shouldTake(true,objection,1920,2020));
            }
        }
    }

    @Test void aCachedWindowCannotAddOrRemoveAnIndependentReaction() {
        speaking=false;
        var wait=new OverlapFloor(this,true,true,false,true,true);
        wait.begin(true);
        voice(wait,60,880);
        String text="哦，那样啊。";
        wait.transcript("unknown",980,false,text,1020);
        wait.transcript("unknown",980,false,text,1120);
        assertFalse(wait.resumeWaitingBody(1520,880,1380,true));
        wait.transcript("unknown",1540,false,text,1580);
        wait.transcript("unknown",1540,false,text,1620);
        assertTrue(wait.resumeWaitingBody(1640,880,1540,true));
        assertFalse(wait.protectedSpeech());
        wait.transcript("unknown",1540,false,"这样好吗？",1660);
        assertFalse(wait.resumeWaitingBody(1700,880,1540,true));
        assertFalse(wait.protectedSpeech());
    }

    @Test void releasingAnUnstartedAnswerOnTwoMatchingReactionsCannotSubmitOrIgnoreNewWords() {
        speaking=false;
        for (String text:List.of("哦，那样啊。","嗯，我在听。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,860);
            wait.transcript("unknown",980,false,text,1060);
            assertFalse(wait.resumeWaitingBody(1560,860,1380,true));
            wait.transcript("unknown",1180,false,text,1280);
            assertFalse(wait.resumeWaitingBody(1420,860,1380,true));
            assertFalse(wait.resumeWaitingBody(1560,860,1380,false));
            assertTrue(wait.resumeWaitingBody(1560,860,1380,true));
            assertFalse(wait.protectedSpeech());
            voice(wait,1580,1720);
            assertFalse(wait.resumeWaitingBody(2400,1720,2300,true));
            wait.transcript("unknown",1920,true,"我想问另一个问题。",2440);
            assertFalse(wait.protectedSpeech());
            assertTrue(wait.shouldTake(true,"我想问另一个问题。",1920,2440));
        }
    }

    @Test void waitingForTheFinalTranscriptCountsSilenceAfterTheLastFrame() {
        speaking=false;
        for (String text:List.of("我在听着呢。","这样子呀。","哦，那样啊。","嗯我再听。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,920);
            wait.transcript("unknown",980,false,text,1130);
            assertFalse(wait.shouldTake(true,text,1560,1740),text);
            assertFalse(wait.protectedSpeech(),text);
            wait.transcript("unknown",1820,true,text,1980);
            assertTrue(wait.protectedSpeech(),text);
        }
    }

    @Test void aCompleteListeningReportDoesNotClearAReplyThatHasNotStarted() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            for (String text:List.of("我听懂了。","行，我记住了。","嗯，我已经写下来了。","好的我抄好了。")) {
                for (int speech:List.of(840,1380,1600,2080)) {
                    var wait=new OverlapFloor(this,true,true,false,true,true);
                    wait.begin(true);
                    voice(wait,60,speech);
                    String kind=wait.resolve("unknown",text,speech+80,speech+140);
                    wait.transcript(kind,speech+80,false,text,speech+140);
                    wait.hint(kind,speech+80);
                    assertFalse(wait.shouldTake(true,text,speech+80,speech+140),text);
                    assertFalse(wait.protectedSpeech());
                    assertFalse(wait.resumeWaitingBody(speech+720,speech,speech+500,true));
                    wait.transcript("unknown",speech+440,false,text,speech+520);
                    assertTrue(wait.resumeWaitingBody(speech+720,speech,speech+500,true));
                    wait.transcript("unknown",speech+900,true,text,speech+960);
                    assertTrue(wait.protectedSpeech(),text);
                }
            }
        }
    }

    @Test void stillSpeakingSubjectIsNotAClearCommand() {
        for (String statement:List.of("我等。","我停。","我想。","我问。")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,600);
            assertEquals("unknown",wait.resolve("request",statement,520,610),statement);
            assertEquals("request",wait.resolve("request",statement,680,740));
            for (String direct:List.of("停。","请等一下。","你停。","打住。","别说了。","不是，换别的。","我等？"))
                assertEquals("request",wait.resolve("request",direct,540,610),direct);
            speaking=true;
            assertEquals("request",wait.resolve("request",statement,540,610));
        }
    }

    @Test void onlyAnOngoingListeningStatementCanWaitPastTheOrdinaryLimit() {
        speaking=false;
        var wait=new OverlapFloor(this,true,true,false,true,true);
        wait.begin(true);
        voice(wait,60,1620);
        String text="好的，我已经写下。";
        wait.transcript("unknown",1300,false,text,1400);
        assertFalse(wait.shouldTake(true,text,1420,1640));
        assertTrue(wait.shouldTake(true,"好的，我还要问。",1420,1640));
        assertTrue(wait.shouldTake(true,text,1420,1980));
        assertTrue(wait.shouldTake(true,text,1420,2400));
    }

    @Test void ordinaryCompletedAcknowledgementsCanUseTwoWindowEvidenceWhileWaitingToo() {
        for (String text:List.of("好的，我听见了。","嗯，我明白了。","行，我知道了。","对，我听到了。")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,1320);
            wait.transcript("unknown",1360,false,text,1500);
            assertFalse(wait.shouldTake(true,text,1360,1500),text);
            assertFalse(wait.protectedSpeech());
            wait.transcript("unknown",1740,true,text,1810);
            assertTrue(wait.protectedSpeech(),text);
        }
        for (String text:List.of("好的，我听见了吗？","嗯，我明白了，可是怎么订？","我想知道了。","好的，我没有听到。",
                "好的，我知道了，停。","行，我听到了，换一个。","嗯，我知道了，不用继续。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,1320);
            wait.transcript("unknown",1360,false,text,1500);
            wait.transcript("unknown",1740,true,text,1810);
            assertFalse(wait.protectedSpeech(),text);
        }
    }

    @Test void partiallyRevisedSpeechNeedsFreshCoverageButCannotConferAgreement() {
        for (boolean cue:List.of(true,false)) {
            speaking=onlyCue=cue;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,980);
            wait.transcript("unknown",860,false,"好，我听。",1000);
            voice(wait,1000,1340);
            String unclear="好，我天天。";
            wait.transcript("unknown",1240,false,unclear,1360);
            voice(wait,1360,1580);
            assertFalse(wait.shouldTake(true,unclear,1540,1580));
            assertFalse(wait.protectedSpeech());
            assertFalse(wait.resumeWaitingBody(1590,1580,1500,true));
            String revision="我听不清，你再讲一次。";
            wait.transcript("unknown",1660,false,revision,1720);
            assertTrue(wait.shouldTake(true,revision,1660,1720));
        }
    }

    @Test void changedRequestOrQuestionCannotBeTreatedAsAReport() {
        speaking=false;
        for (String text:List.of("我听懂了吗？","能帮我写下来吗？","我没有记好。","我记下了，但条件变了。",
                "我听懂了，换个话题。","我记下的是几点？","我记错了。","好，我写错了，应该怎么改？")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,920);
            wait.transcript("unknown",980,false,"我记住了。",1130);
            voice(wait,1160,1680);
            wait.transcript("unknown",1780,true,text,1960);
            assertFalse(wait.protectedSpeech(),text);
            assertTrue(wait.shouldTake(true,text,1780,1960),text);
        }
    }

    @Test void aReportCannotHoldAnUnheardAnswerWhenAudioContinuesOrTimeExpires() {
        speaking=false;
        for (String text:List.of("我在听着呢。","哦，这样呀。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,920);
            wait.transcript("unknown",980,false,text,1120);
            assertTrue(wait.shouldTake(true,text,2380,2380),text);
            voice(wait,2440,2680);
            wait.transcript("unknown",2700,false,"其实我没有听清。",2780);
            assertTrue(wait.shouldTake(true,"其实我没有听清。",2700,2780),text);
        }
    }

    @Test void aRepeatedCompleteReactionCanPreserveAnUnheardAnswer() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            for (String text:List.of("哦，这样呀。","我那样啊。","这样啊。")) {
                var wait=new OverlapFloor(this,true,true,false,true,true);
                wait.begin(true);
                voice(wait,60,740);
                wait.transcript("unknown",780,false,text,860);
                assertFalse(wait.shouldTake(true,text,820,880),text);
                assertFalse(wait.protectedSpeech());
                wait.transcript("unknown",960,true,text,1160);
                assertTrue(wait.protectedSpeech(),text);
                assertFalse(wait.shouldTake(true,text,960,1160));
            }
        }
    }

    @Test void aQuestionAfterAnApparentResponseMustStillTakeAnUnheardAnswer() {
        speaking=false;
        for (String text:List.of("我在听着呢？","我没在听。","那我再听一次。","我这样吗？","那样啊？","这样真的可以吗？","这样啊，我想问另外一件事。","先停下。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,720);
            wait.transcript("unknown",740,false,"哦，这样呀。",840);
            wait.transcript("unknown",960,true,text,1040);
            assertFalse(wait.protectedSpeech(),text);
            assertTrue(wait.shouldTake(true,text,960,1040),text);
        }
        var one=new OverlapFloor(this,true,true,false,true,true);
        one.begin(true);
        voice(one,60,720);
        one.transcript("unknown",960,true,"这样呀。",1040);
        assertFalse(one.protectedSpeech());
        assertTrue(one.shouldTake(true,"这样呀。",960,1040));
    }

    @Test void anUncoveredTailCanDelayCancellationButNeverAuthorizePlaybackOrStopARevision() {
        speaking=false;
        for (String text:List.of("行，请往下讲吧。","请接着说。","嗯，你先讲。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,80,1420);
            wait.transcript("unknown",1260,false,text,1480);
            assertFalse(wait.shouldTake(true,text,1780,1880),text);
            assertTrue(wait.block(1880,1420,false,true,text,1780));
            assertFalse(wait.protectedSpeech());
            assertTrue(wait.shouldTake(true,text,2100,2110),text);
            String question="其实是想问最晚几点回来？";
            wait.transcript("unknown",2200,true,question,2220);
            assertTrue(wait.shouldTake(true,question,2200,2240));
        }
    }

    @Test void aRepeatedOpeningDoesNotChangeTheMeaningOfAFullHandoff() {
        var signals=new OverlapSignals(true);
        for (String text:List.of("请，请接着说。","您往，您往下讲吧。","你先你先讲。","请接着请接着说。"))
            assertTrue(signals.cedesTurn(text),text);
        for (String text:List.of("好了好了。","好好。","你你可以继续办理吗？","请请接着说时间。","不不，请继续说。",
                "等等，先停。","您您接着说，不过先讲价格。","你你说的是哪一个？","我我来讲。","您您重复一遍。","问题问题。"))
            assertFalse(signals.cedesTurn(text),text);
    }

    @Test void delayedReplyDoesNotLoseItsTurnToAnIncompleteHandoff() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            for (String text:List.of("行，您接着讲吧。","好，您往下说。","嗯，请继续讲。","Please go on.")) {
                var wait=new OverlapFloor(this,true,true,false,true,true);
                wait.begin(true);
                voice(wait,100,1100);
                String prefix="行，您";
                wait.transcript("unknown",760,false,prefix,1140);
                assertFalse(wait.shouldTake(true,prefix,1080,1140));
                if (!cue) assertTrue(wait.block(1160,1100,false,true,prefix,1080));
                String hint=wait.resolve(ReplyPolicy.intent(text),text,1220,1340);
                wait.transcript(hint,1220,false,text,1340);
                wait.hint(hint,1220);
                assertTrue(wait.protectedSpeech(),text);
                assertFalse(wait.shouldTake(true,text,1300,1380));
                voice(wait,1440,2020);
                String change="我还想问每个月要花多少钱？";
                String revised=wait.resolve("unknown",change,2180,2220);
                wait.transcript(revised,2180,true,change,2220);
                wait.hint(revised,2180);
                assertFalse(wait.protectedSpeech());
                assertTrue(wait.shouldTake(true,change,2180,2220));
            }
        }
    }

    @Test void aFreshQuestionAndATimeoutBothEndTheIncompleteHandoff() {
        speaking=false;
        for (String text:List.of("好，那要等多久？","那多少钱？","不要继续讲了。","你接着讲新的要求。","可以继续办理吗？","您先说价格。")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,100,1100);
            String hint=wait.resolve(ReplyPolicy.intent(text),text,1220,1340);
            wait.transcript(hint,1220,false,text,1340);
            wait.hint(hint,1220);
            assertTrue(wait.shouldTake(true,text,1220,1340),text);
        }
        for (String text:List.of("我想办","您接")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,100,1100);
            wait.transcript("unknown",800,false,text,1140);
            assertTrue(wait.shouldTake(true,text,1700,1760));
            wait.transcript("unknown",1780,true,text,1780);
            assertTrue(wait.shouldTake(true,text,1780,1800));
        }
        var wait=new OverlapFloor(this,true,true,false,true,true);
        wait.begin(true);
        voice(wait,100,1100);
        wait.transcript("unknown",840,false,"多少钱？",1140);
        assertTrue(wait.shouldTake(true,"多少钱？",1080,1140));
        wait.hint("request",1160);
        assertTrue(wait.shouldTake(true,"好，请接着说。",1180,1280));
    }

    @Test void theSameSelfReportWithChangingFirstSoundCanOnlyDelayAnUnstartedPause() {
        for (String last:List.of("哦我听着。","我听不清。","帮我听。","好，我听到了吗？","嗯，我记错了。","我还想问。")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,80,560);
            f.shortAsr("嗯，我听。",520,560);
            assertFalse(block(f,560,""));
            f.transcript("unknown",500,false,"好，我听。",580);
            assertFalse(block(f,580,"好，我听。"));
            voice(f,580,780);
            f.shortAsr(last,720,780);
            var known=new OverlapSignals(true);
            assertTrue(known.shortAsr("嗯，我听。",520,560,80));
            assertTrue(known.sameActivity("好，我听。",500,580,80));
            assertTrue(known.shortAsr(last,720,780,80));
            assertEquals(last.startsWith("哦"),known.sameActivity("好，我听。",500,780,80),last);
            if (last.startsWith("哦")) assertFalse(block(f,780,"好，我听。"));
            if (last.contains("不清")) {
                voice(f,800,850);
                f.transcript("unknown",800,false,last,840);
                assertTrue(block(f,840,last),last);
            }
        }
    }

    @Test void anUnconfirmedSelfReportExpiresAndDoesNotFollowTheNextSpeaker() {
        var signals=new OverlapSignals(true);
        signals.shortAsr("好，我写。",420,450,0);
        assertTrue(signals.sameActivity("好，我写。",400,460,0));
        assertFalse(signals.sameActivity("好，我写。",400,1200,0));
        signals.clear();
        signals.shortAsr("他我写。",1440,1480,1020);
        assertFalse(signals.sameActivity("他我写。",1420,1490,1020));
    }
}
