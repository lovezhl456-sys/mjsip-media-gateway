package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 抢话、暂停和恢复的时限。用户、识别和判轮证据互相独立。 */
class OverlapFloorTest extends OverlapCallFixture {
    @Test void aGrowingVoicedWindowCanRepeatAContentWordBeforeTheFirstSpeechVote() {
        for (String opening:List.of("我班。","你车。","我哥。","您呢。","我在。","我听。","你说。","我去。","您好。")) {
            for (int variant=0;variant<4;variant++) {
                var f=new OverlapFloor(this,true,true,false,true,true);
                f.begin(true);
                voice(f,60,340);
                assertTrue(f.shortAsr(opening,280,340));
                assertFalse(block(f,340,""));
                voice(f,360,420);
                if (variant==3) f.transcript("unknown",350,false,"我在听。",420);
                String suffix=variant==1?"我呀。":opening;
                assertTrue(f.shortAsr(suffix,variant==2?300:360,420));
                boolean eligible=variant==0 && List.of("我班。","你车。","我哥。").contains(opening);
                assertEquals(eligible,block(f,420,variant==3?"我在听。":""),opening+" "+variant);
                assertFalse(f.shouldTake(false,"",360,420));
                assertTrue(speaking);
                f.dismiss(440);
                assertFalse(f.protectingPlayback());
            }
        }
    }

    @Test void repeatedBriefTextCannotSurviveARecipientVoteOrTheNextTurn() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,60,420);
        assertTrue(f.shortAsr("我哥。",280,340));
        assertTrue(f.shortAsr("我哥。",360,420));
        assertTrue(block(f,420,""));
        f.observe("third_party",440,460,"");
        assertFalse(block(f,460,""));
        f.dismiss(500);
        f.begin(true);
        voice(f,620,980);
        assertTrue(f.shortAsr("我哥。",920,980));
        assertFalse(block(f,980,""));
    }

    @Test void aFreshMainAndSpeechVoteCanBridgeOnlyTheTailOfAnExistingPause() {
        for (String variant:List.of("active","neverPaused","conflict","aside","backchannel","noVote","silence")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,340);
            assertTrue(f.shortAsr("我哥。",280,340));
            voice(f,360,420);
            assertTrue(f.shortAsr("我哥。",360,420));
            if (!variant.equals("neverPaused")) assertTrue(block(f,420,""));
            String main=variant.equals("conflict") ? "我在听。" : "我哥。";
            f.transcript("unknown",450,false,main,540);
            if (!variant.equals("noVote"))
                f.observe(variant.equals("aside") ? "third_party" :
                        variant.equals("backchannel") ? "backchannel" : "speak",440,560,main);
            voice(f,440,variant.equals("silence") ? 580 : 720);
            assertEquals(variant.equals("active"),block(f,720,main),variant);
            assertFalse(f.shouldTake(false,main,450,720),variant);
            if (variant.equals("active")) {
                f.observe("third_party",740,760,main);
                assertFalse(block(f,760,main));
            }
            assertTrue(speaking);
            f.dismiss(800);
        }
    }

    @Test void ambiguousPronounMayOnlyPauseWhenTwoWindowsAndDetectorSupportSpeech() {
        for (String text:List.of("我这","我家","我爸","你店","您那","我妈","您呢","你是的","你说","我在","您好","我去","我听")) {
            for (int variant=0;variant<4;variant++) {
                var f=new OverlapFloor(this,true,true,false,true,true);
                f.begin(true);
                voice(f,60,560);
                assertTrue(f.shortAsr(text,460,560));
                if (variant!=1) f.observe("speak",400,560,"");
                String main=variant==2?"":variant==3?"嗯嗯":text;
                if (!main.isEmpty()) f.transcript("unknown",420,false,main,560);
                boolean plausible=List.of("我家","我爸","你店","我妈").contains(text);
                assertEquals(plausible && variant==0,block(f,560,main),text+" "+variant);
                assertFalse(f.shouldTake(false,main,420,560));
                assertTrue(speaking);
            }
        }
    }

    @Test void waitForMoreWordsBeforePausingOnAConversationalPrefix() {
        for (String opening:List.of("您啊。","我这样。","我在。","你好的。")) {
            var floor=new OverlapFloor(this,true,true,false,true,true);
            floor.begin(true);
            voice(floor,60,380);
            assertTrue(floor.shortAsr(opening,280,360));
            assertFalse(block(floor,380,""));
            assertFalse(floor.protectedSpeech());
            voice(floor,400,580);
            floor.transcript("unknown",540,false,"我这样做行不行？",580);
            assertTrue(block(floor,580,"我这样做行不行？"));
        }
    }

    @Test void firstMainTranscriptCanPauseBeforeTheFirstPositiveDetectorTick() {
        for (int mode=0;mode<5;mode++) {
            var f=new OverlapFloor(this,mode!=1,mode!=2,mode==3,mode!=0 && mode!=3);
            f.begin(true);
            voice(f,60,560);
            f.transcript("unknown",440,false,"需要",560);
            assertEquals(mode==4,block(f,560,"需要"));
            assertFalse(f.shouldTake(false,"需要",440,560));
        }
        assertEquals(1,Collections.frequency(events,"responsive_asr"));
        assertTrue(speaking);
    }

    @Test void freshSpeechTickCanPauseButCannotClearOnItsOwn() {
        for (String token:List.of("speak","taken")) {
            var f=begin();
            voice(f,60,400);
            f.observe(token,320,400,"");
            assertTrue(block(f,400,""));
            assertTrue(events.contains("responsive_atd"));
            assertFalse(f.shouldTake(true,"",640,640));
            assertFalse(block(f,600,""));
            assertTrue(events.contains("playback_resumed"));
        }
    }

    @Test void singlePeaksDuplicateFramesAndSeparateBurstsCannotImitateSustainedSpeech() {
        var f=begin();
        voice(f,60,240);
        for (int i=0;i<20;i++) f.voice(520);
        f.transcript("unknown",460,false,"如果",520);
        f.observe("speak",480,520,"如果");
        assertFalse(block(f,520,"如果"));
        assertFalse(events.contains("playback_paused"));
    }

    @Test void staleFutureEmptyAndPreviousWindowEvidenceCannotPause() {
        var f=begin();
        voice(f,60,840);
        f.observe("speak",320,840,"");
        f.transcript("unknown",440,false,"如果",840);
        assertFalse(block(f,840,"如果"));
        f.transcript("unknown",920,false,"如果",840);
        assertFalse(block(f,840,"如果"));
        f.transcript("unknown",780,false,"",840);
        assertFalse(block(f,840,""));
        assertTrue(f.shortAsr("如果",800,840));
        f.dismiss(840);
        f.begin(true);
        voice(f,880,1220);
        assertFalse(block(f,1220,""));
    }

    @Test void negativeVotesAndProtectedHintsImmediatelyResumeOnce() {
        for (String reason:List.of("third_party","backchannel","ack","aside","echo")) {
            var f=begin();
            voice(f,60,420);
            assertTrue(f.shortAsr("还要多久",380,420));
            assertTrue(block(f,420,""));
            voice(f,440,680);
            if ("third_party".equals(reason) || "backchannel".equals(reason)) f.observe(reason,640,680,"");
            else f.hint(reason,640);
            assertFalse(block(f,680,""));
            assertFalse(f.shouldTake(true,"还要多久",660,680));
            f.dismiss(700);
            assertEquals(1,Collections.frequency(events,"playback_resumed"));
        }
    }

    @Test void recentSocialWordsOutweighRawSpeechActivityAndCanUndoAPause() {
        for (String words:List.of("嗯嗯","我在听","妈妈你看","你接着说","哥哥等一下")) {
            var f=begin();
            voice(f,60,420);
            f.observe("speak",320,420,"");
            assertTrue(block(f,420,""));
            f.transcript("unknown",400,false,words,440);
            assertFalse(block(f,440,words),words);
            assertTrue(events.contains("playback_resumed"));
            assertTrue(speaking);
        }
    }

    @Test void impossibleToRenewFromRepeatedPollingAndNewerCoverageIsStillBounded() {
        for (boolean advance:List.of(false,true)) {
            var f=begin();
            voice(f,60,400);
            f.observe("speak",320,400,"");
            assertTrue(block(f,400,""));
            int timeout=advance ? 1360 : 1040;
            for (int at=420;at<=timeout;at+=20) {
                f.voice(at);
                if (advance && at%320==0) f.observe("speak",at,at,"");
                assertEquals(at<timeout,block(f,at,""));
            }
            f.observe("speak",timeout,timeout,"");
            assertFalse(block(f,timeout+20,""));
            assertEquals(1,Collections.frequency(events,"playback_paused"));
            assertEquals(1,Collections.frequency(events,"playback_resumed"));
        }
    }

    @Test void weakVoiceNeedsBothMoreSpeechAndLanguage() {
        var f=begin();
        f.soft();
        voice(f,60,500);
        f.observe("speak",320,500,"");
        assertFalse(block(f,500,""));
        f.voice(520);
        assertFalse(block(f,520,""));
        assertTrue(f.shortAsr("附近哪里",480,520));
        assertTrue(block(f,520,""));
        assertFalse(f.shouldTake(false,"",520,520));
    }

    @Test void permissionQuestionCanPauseButCannotRetireAnAnswer() {
        for (String text:List.of("可以直接用","可以换成明天吗","可以把时间提前吗","可以先带上吗")) {
            var f=begin();
            voice(f,7300,7800);
            f.transcript("unknown",7660,false,"可以",7800);
            assertFalse(block(f,7800,"可以"));
            voice(f,7820,7980);
            assertTrue(f.shortAsr(text,7920,7980));
            assertTrue(block(f,7980,"可以"),text);
            assertFalse(f.shouldTake(false,"可以",7980,7980));
            f.hint("ack",8000);
            assertFalse(block(f,8000,"可以"));
            assertTrue(events.contains("playback_resumed"));
        }
    }

    @Test void permissionPrefixCannotOverrideAgreementAsideOrEarlierPolicy() {
        for (String text:List.of("可以","可以的","可以继续","可以你先说","可以直接","可以把话说完",
                "可以换成你来讲","可以把水拿过来","可以直接用妈妈的","可以先带小朋友过去")) {
            var f=begin();
            voice(f,60,560);
            f.observe("speak",320,560,text);
            f.transcript("unknown",440,false,text,560);
            assertFalse(block(f,560,text),text);
        }
        var old=new OverlapFloor(this,true,true,true,false);
        old.begin(true);
        voice(old,60,560);
        old.observe("speak",320,560,"");
        old.transcript("unknown",440,false,"可以直接用",560);
        assertFalse(block(old,560,"可以直接用"));
        var current=begin();
        voice(current,60,560);
        current.transcript("unknown",440,false,"可以直接用",560);
        assertTrue(block(current,560,"可以直接用"));
        assertTrue(current.shortAsr("可以的",520,580));
        assertFalse(block(current,580,"可以直接用"));
    }

    private OverlapFloor afterVote(String token,boolean weak,int arrival) {
        var f=begin();
        if (weak) f.soft();
        voice(f,7880,arrival);
        f.observe(token,8000,arrival,"");
        return f;
    }

    @Test void isolatedThirdPartyVoteAllowsOnlyAPauseAfterNewQuestionEvidence() {
        // 实拨的覆盖时间和主识别回调时钟。部分稿内容、短稿到达时间及中间一拍为模拟值。
        for (int mainAt:List.of(8340,8380)) for (boolean newSpeech:List.of(false,true)) {
            int arrival=mainAt==8340 ? 8080 : 8100;
            var f=afterVote("third_party",false,arrival);
            int decision=newSpeech ? 8440 : 8560;
            for (int now=arrival+20;now<=8740;now+=20) {
                f.voice(now);
                if (now==mainAt) f.transcript("unknown",8240,false,"需要",now);
                if (now==8440 && newSpeech) f.observe("speak",8320,now,"需要");
                if (now==8560) assertTrue(f.shortAsr("需要预约",8500,now));
                assertEquals(now>=decision,block(f,now,now>=mainAt ? "需要" : ""),String.valueOf(now));
                if (now>=decision && now<8640) {
                    assertTrue(f.defer(now));
                    assertFalse(f.shouldTake(true,"需要预约",now,now));
                }
            }
            assertTrue(events.contains(newSpeech ? "responsive_atd" : "responsive_asr"));
            assertFalse(events.contains("playback_resumed"));
            f.observe("taken",8640,8740,"需要");
            assertTrue(f.shouldTake(true,"需要",8640,8740));
        }
    }

    @Test void agreementOnSideConversationOrARepeatedNegativeCannotShortenProtection() {
        for (var words:List.of("快点拿水","需要你帮忙","需要我过来吗","需要爸爸","妈妈需要","你先说","需要","什么颜色")) {
            var f=afterVote("third_party",false,8080);
            voice(f,8100,8560);
            String main=words.equals("什么颜色") ? "需要" : words.substring(0,2);
            f.transcript("unknown",8240,false,main,8340);
            assertTrue(f.shortAsr(words,8500,8560));
            assertFalse(block(f,8560,main),words);
        }
        for (String reason:List.of("weak","repeat","backchannel","stale","silent","older")) {
            var f=afterVote(reason.equals("backchannel") ? reason : "third_party",reason.equals("weak"),8080);
            voice(f,8100,8560);
            f.transcript("unknown",reason.equals("stale") ? 8100 : 8240,false,"需要",8340);
            if (reason.equals("repeat")) f.observe("third_party",8320,8420,"需要");
            if (reason.equals("silent")) f.observe("silent",8320,8420,"需要");
            else if (reason.equals("older")) f.observe("speak",7680,8420,"需要");
            else assertTrue(f.shortAsr("需要预约",8500,8560));
            assertFalse(block(f,8560,"需要"),reason);
        }
    }

    @Test void repeatedAsideStaysProtectedAndAnExplicitAddresseeCanUndoEarlyReview() {
        var f=afterVote("third_party",false,8080);
        voice(f,8100,8420);
        f.observe("third_party",8320,8420,"");
        voice(f,8440,8840);
        f.transcript("unknown",8620,false,"需要",8740);
        assertTrue(f.shortAsr("需要预约",8760,8840));
        assertFalse(block(f,8840,"需要"));

        f=afterVote("third_party",false,8080);
        voice(f,8100,8440);
        f.transcript("unknown",8240,false,"需要",8340);
        f.observe("speak",8320,8440,"需要");
        assertTrue(block(f,8440,"需要"));
        voice(f,8460,8560);
        assertTrue(f.shortAsr("需要你帮忙",8500,8560));
        assertFalse(block(f,8560,"需要"));
        assertEquals(1,Collections.frequency(events,"playback_resumed"));
        assertFalse(f.shouldTake(true,"需要你帮忙",8560,8560));
    }

    @Test void oneWholeTickIsRequiredAndNewProtectionImmediatelyReleasesPlayback() {
        for (String second:List.of("backchannel","third_party","ack","aside","echo")) {
            var f=afterVote("third_party",false,8080);
            voice(f,8100,8320);
            f.transcript("unknown",8240,false,"需要",8320);
            assertTrue(f.shortAsr("需要预约",8300,8320));
            assertFalse(block(f,8320,"需要"));
            f.voice(8340);
            assertTrue(block(f,8340,"需要"));
            if ("backchannel".equals(second) || "third_party".equals(second)) f.observe(second,8320,8420,"需要");
            else f.hint(second,8400);
            assertFalse(block(f,8420,"需要"),second);
            assertFalse(f.shouldTake(true,"需要预约",8420,8420));
            assertEquals(1,Collections.frequency(events,"playback_resumed"));
        }
    }

    @Test void explicitStopIsFastWhileShortRequestsWaitForConfirmation() {
        var f=begin();
        for (String text:List.of("","我想","等","我打算换成")) {
            assertEquals("unknown",f.resolveShort("request",text,360,420));
        }
        assertEquals("unknown",f.resolve("request","我想",360,420));
        assertEquals("request",f.resolveShort("request","请停一下",360,420));
        f.hint("request",360);
        assertTrue(f.shouldTake(false,"",360,420));
    }

    @Test void actualTurnStartRetiresOneAnswerWithoutReturningAnOldFrame() {
        var turns=new AtdTurns(this,true,true,true,true,true,
                new AtdTurns.FollowUp(false,false,false,false,false,true));
        ObjectMapper json=new ObjectMapper();
        for (now=60;now<=1000;now+=20) {
            turns.voice(now);
            if (now==320 || now==640) turns.tick(json.createObjectNode().put("token","silent").put("end_ms",now));
            if (now==360) turns.shortHint(owner,"request",320,"");
            if (now==400) turns.shortHint(owner,"request",380,"我想");
            if (now==560) turns.result(owner,1,440,"需要",false,"unknown");
            assertEquals(now>=560,turns.deferPlayback(now,true));
            assertTrue(speaking);
        }
        var tick=json.createObjectNode().put("token","taken").put("end_ms",960);
        tick.putArray("events").addObject().put("type","turn_start").put("start_ms",0);
        turns.tick(tick);
        assertFalse(speaking);
        assertFalse(turns.deferPlayback(now,true));
        assertFalse(events.contains("playback_resumed"));
        assertEquals(1,Collections.frequency(events,"floor_taken"));
    }

    @Test void softConsonantsCanLinkAdjacentSyllablesForOnePauseButCannotClear() {
        for (String mode:List.of("linked","noText","long","noise","repeat","aside","ack")) {
            speaking=true;
            events.clear();
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,160);
            f.softFrame(180,mode.equals("noise") ? 20 : 70);
            f.softFrame(mode.equals("repeat") ? 180 : 200,84);
            voice(f,mode.equals("long") ? 360 : 300,400);
            String main=switch(mode){
                case "noText" -> "";
                case "aside" -> "老陈帮我把包拿来";
                case "ack" -> "嗯对的";
                default -> "有什么办法";
            };
            f.observe("speak",320,400,main);
            String type=f.resolve("unknown",main,380,400);
            f.transcript(type,380,false,main,400);
            f.hint(type,380);
            assertEquals(mode.equals("linked"),f.block(400,400,true,false,main,320),mode);
            assertFalse(f.shouldTake(false,main,380,400));
            assertFalse(events.contains("floor_taken"));
        }
    }

    @Test void simultaneousFollowupRequiresCurrentPairedQuestionAndCannotCancelAfterResume() {
        for (String mode:List.of("paired","late","noSpeech","aside","mainOnly","different","unsure","expired")) {
            var f=begin();
            f.begin(true,!mode.equals("late"));
            String text="没带雨伞呢。";
            for (int at=60;at<=920;at+=20) {
                voice(f,at,at);
                if (at==220 && !mode.equals("noSpeech")) f.observe("speak",220,at,"");
                if (at==420) f.transcript("unknown",at,false,"没带",at);
                if (at==760) f.transcript("unknown",at,false,"没带雨伞",at);
                if (at==580 && mode.equals("aside")) f.observe("third_party",560,at,"");
                f.block(at,at,true,false,"没带雨伞",0);
            }
            if (!mode.equals("mainOnly")) f.shortAsr(mode.equals("different")?"没带雨衣呢。":text,980,1020);
            assertFalse(f.confirmedCondition(1040),mode);
            if (mode.equals("expired")) f.block(1500,920,true,false,text,1280);
            f.transcript("unknown",1120,false,mode.equals("unsure")?"没带雨伞。":text,1220);
            assertEquals(mode.equals("paired"),f.confirmedCondition(1220),mode);
            assertFalse(f.confirmedCondition(1650),mode);
            f.dismiss(1700);
            assertFalse(f.confirmedCondition(1710));
        }
    }

    @Test void missingConditionIsNotAnAcknowledgementAndCannotInventATurnStart() {
        for (boolean opened:List.of(false,true)) {
            var t=duringReply();
            for (int at=60;at<=960;at+=20) {
                now=at;
                if (opened) t.softVoice(at,0); else t.voice(at);
                if (at==320 || at==640) tick(t,at,"speak");
                if (at==540) t.result(owner,1,420,"没有",false,"unknown");
                if (at==900) t.result(owner,2,780,"没有地方呢",false,"unknown");
            }
            assertFalse(t.protectedPlayback());
            assertTrue(t.deferPlayback(960,true));
            if (opened) {
                tick(t,960,"taken","turn_start");
                assertFalse(speaking);
                tick(t,1280,"silent");
                tick(t,1600,"turn_end","turn_end");
                expectedReply="没有地方呢";
                t.result(owner,3,1600,expectedReply,true,"unknown");
                assertEquals(1,Collections.frequency(events,"commit"));
            } else {
                tick(t,960,"silent");
                assertTrue(speaking);
                assertFalse(t.deferPlayback(1160,true));
                assertTrue(events.contains("playback_resumed"));
                assertFalse(events.contains("floor_taken"));
            }
        }
    }
}
