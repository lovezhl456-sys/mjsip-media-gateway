package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 来电人的话是说给系统还是旁人，后续更正如何推翻临时判断。 */
class RecipientOverlapTest extends OverlapCallFixture {
    @Test void aShortAddressMustCoverSpeechAndCannotUndoAnExplicitTakeover() {
        speaking=true;
        var floor=new OverlapFloor(this,true,true,false,true,true);
        floor.begin(true);
        voice(floor,100,420);
        assertFalse(floor.addressed(480,"mō"));
        onlyCue=true;
        floor.begin(true);
        voice(floor,100,420);
        assertFalse(floor.addressed(400,"mō"));
        assertTrue(floor.addressed(480,"mō"));
        floor.hint("request",440);
        assertFalse(floor.addressed(480,"mō"));
        floor.begin(true);
        voice(floor,100,1090);
        assertFalse(floor.addressed(1120,"mō"));
        floor.begin(true);
        voice(floor,100,420);
        onlyCue=false;
        assertFalse(floor.addressed(480,"mō"));
    }

    @Test void onlyEvidenceOfACompleteReportCanExtendTheAddressLimit() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            var floor=new OverlapFloor(this,true,true,false,true,true);
            floor.begin(true);
            voice(floor,60,1480);
            assertFalse(floor.addressed(1500,"您呐。"));
            assertFalse(floor.addressed(1500,"你我没有写下来。"));
            assertFalse(floor.addressed(1400,"你我已经抄好了。"));
            assertTrue(floor.addressed(1500,"你我已经抄好了。"));
            floor.hint("ack",1500);
            assertTrue(floor.protectedSpeech());
            floor.voice(1560);
            assertFalse(floor.protectedSpeech());
            voice(floor,1580,2380);
            assertFalse(floor.addressed(2460,"你我已经抄好了。"));
        }
    }

    @Test void uncertainShortDetailDoesNotBlockGenuineQuestionsOrGetReused() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,120,860);
        String words="嗯，我听着呢。";
        f.transcript("ack",880,false,words,940);
        f.hint("ack",880);
        assertTrue(f.shortAsr("请我听着呢。",1000,1100));
        f.transcript("ack",1120,false,words,1180);
        f.hint("ack",1120);
        f.softFrame(1240,90);
        assertTrue(f.shortAsr("请我听着呢。",1380,1460));
        f.begin(true);
        voice(f,2000,2600);
        assertTrue(f.shortAsr("请我听着呢。",2680,2740));
    }

    @Test void twoUncertainNamesAndAContinuedPhysicalVerbAllowTheFullMainPhrase() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,220,1120);
        f.shortAsr("正明帮。",840,900);
        f.transcript("unknown",940,false,"证明帮我。",1000);
        assertFalse(f.shouldTake(true,"证明帮我。",1040,1120));
        f.shortAsr("这正明帮我送。",1140,1200);
        assertFalse(f.shouldTake(true,"证明帮我。",1140,1200));
        assertFalse(f.protectedSpeech());
        assertTrue(f.shouldTake(true,"帮我查一下配送时间好吗？",1300,1360));
    }

    @Test void oneNewShortTranscriptCanClarifyTheMovementWithoutSettlingTheAddressee() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,220,1120);
        f.shortAsr("老钱帮。",840,900);
        f.transcript("unknown",940,false,"千钱帮忙。",1000);
        assertFalse(f.shouldTake(true,"千钱帮忙。",1040,1120));
        f.shortAsr("来两千帮我递。",1140,1200);
        assertFalse(f.shouldTake(true,"千钱帮忙。",1140,1200));
        assertFalse(f.protectedSpeech());
        assertTrue(f.shouldTake(true,"帮我把发票寄给我好吗？",1180,1220));
        assertTrue(f.shouldTake(true,"千钱帮忙。",1700,1780));
        for (String query:List.of("麻烦帮我查订单。","等下，我想听一遍。","老钱能替我递吗？","老钱帮我递交申请。")) {
            f.begin(true);
            voice(f,2020,2920);
            f.shortAsr("老钱帮。",2640,2700);
            f.transcript("unknown",2740,false,"千钱帮忙。",2800);
            f.shortAsr(query,2940,3000);
            assertTrue(f.shouldTake(true,"千钱帮忙。",2940,3000),query);
            f.dismiss(3040);
        }
    }

    @Test void twoUnfinishedVocativesCanDelayButNeverAuthorizeAnAside() {
        for (String[] words:List.of(new String[]{"郑明帮","证明帮我。"},new String[]{"李元替我","梨园替我拿。"})) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,220,1120);
            f.shortAsr(words[0],840,900);
            f.transcript("unknown",940,false,words[1],1000);
            assertFalse(f.shouldTake(true,words[1],1040,1120));
            assertFalse(f.protectedSpeech());
            assertTrue(f.shouldTake(true,"我想查上次订单",1260,1320));
            assertTrue(f.shouldTake(true,words[1],1300,1400));
        }
        for (String prompt:List.of("请你帮我","麻烦帮我","能否替我","需要帮我","我想帮我","李元替我查订单","证明帮我吗？")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,220,1120);
            f.shortAsr(prompt,840,900);
            assertTrue(f.shouldTake(true,prompt,1040,1120),prompt);
        }
    }

    @Test void anIncompleteBilingualPartialGetsOneChanceToCatchUpWithCurrentAcknowledgement() {
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,220,880);
        f.transcript("unknown",580,false,"no对",695);
        f.shortAsr("您对的。",840,900);
        f.observe("taken",880,980,"no对");
        assertFalse(f.shouldTake(true,"no对",880,980));
        assertTrue(f.shouldTake(true,"no对",1000,1100));
        f.transcript("unknown",1020,false,"您对我说了什么？",1120);
        assertTrue(f.shouldTake(true,"您对我说了什么？",1020,1120));
        for (var current:List.of("几点","您是谁","不要","我不","等一下","不行","go on?","别说了")) {
            f.begin(true);
            voice(f,220,880);
            f.transcript("unknown",580,false,current,695);
            f.shortAsr("您对的。",840,900);
            f.observe("taken",880,980,current);
            assertTrue(f.shouldTake(true,current,880,980),current);
        }
    }

    @Test void aRoomDirectionMayStartWithAVocativeEvenWhenTheNameOrObjectChanges() {
        for (String text:List.of("老顾，帮我摆餐具。","晶晶，快！","阿玉，快过来吧。","小江，快过来把盘子")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,200,1180);
            assertFalse(f.shouldTake(true,text,1260,1310),text);
            assertFalse(f.protectedSpeech());
            assertTrue(f.shouldTake(true,text,2360,2410),text);
        }
        var f=new OverlapFloor(this,true,true,false,true,true);
        f.begin(true);
        voice(f,220,960);
        f.shortAsr("小石帮",820,920);
        f.transcript("unknown",940,false,"消失帮文。",1020);
        assertFalse(f.shouldTake(true,"消失帮文。",1040,1080));
        assertTrue(f.shouldTake(true,"消失帮文。",1440,1500));
        for (String reply:List.of("我要停一下","请告诉我收费标准","能帮我订吗","要怎么弄","换成三位","我不是这个意思")) {
            f.begin(true);
            voice(f,220,960);
            f.shortAsr("小石帮",820,920);
            assertTrue(f.shouldTake(true,reply,1040,1080),reply);
        }
    }

    private AtdTurns guardedTurn(String shortWords,String early,String expanded) {
        var t=duringReply();
        for (int at=60;at<=960;at+=20) {
            now=at;
            t.voice(at);
            if (at==320 || at==640) tick(t,at,"speak");
            if (at==400 && !shortWords.isEmpty()) t.shortHint(owner,ReplyPolicy.intent(shortWords),380,shortWords);
            if (at==540) t.result(owner,1,420,early,false,ReplyPolicy.intent(early));
            if (at==920) t.result(owner,2,780,expanded,false,ReplyPolicy.intent(expanded));
            t.deferPlayback(at,true);
        }
        tick(t,960,"taken","turn_start");
        assertTrue(speaking,expanded);
        assertTrue(t.protectedPlayback(),expanded);
        assertFalse(t.deferPlayback(960,true));
        tick(t,1280,"silent");
        tick(t,1600,"turn_end","turn_end");
        return t;
    }

    @Test void aVocativeSurvivesTakenAndSkipsTheExtraReplyEvenWithoutPunctuation() {
        for (var pair:List.of(List.of("妈","妈晚","妈碗在桌上"), List.of("爸","爸","门外有人叫你"),
                List.of("","妹妹","妹妹，过来拿东西"),List.of("姐","姐","姐姐，水放哪儿了"),
                List.of("","师傅","师傅前面停车"), List.of("","宝贝","宝贝衣服穿反了"),
                List.of("哥","钥匙","钥匙在你包里"),List.of("","妈妈","妈妈，你看见眼镜了吗"),
                List.of("","奶奶","奶奶，点心放在桌上了"),List.of("","妈","妈，这不是你的"),
                List.of("","嗯","嗯，我听着呢"),List.of("","哦","哦，这样啊"),
                List.of("","恩","恩我在听"),List.of("","嗯","嗯，我在听你说呢"),
                List.of("","让我","让我接着听"),List.of("","等我","等我再听"),List.of("","等","等我再听"),
                List.of("","喔","喔，是这样啊！"),List.of("","奥","奥这样呀"),List.of("","噢","噢，这样子啊"),
                List.of("","好","好，你接着说"),List.of("","可以","可以的"),
                List.of("","姐姐","姐姐快来看这边"),List.of("","师父","师父，下一站靠边"))) {
            String full=pair.get(2);
            var t=guardedTurn(pair.get(0),pair.get(1),full);
            t.result(owner,3,1600,full,true,ReplyPolicy.intent(full));
            assertTrue(events.containsAll(List.of("keep_speaking","asr_final","window_end")),full);
            assertTrue(speaking,full);
            assertFalse(events.contains("floor_taken"),full);
        }
    }

    @Test void aLaterQuestionCanReviseTheAddressEvenAtFinalRecognition() {
        for (var pair:List.of(List.of("妈妈","妈妈生日送什么好"),List.of("老师","老师，能帮我查一下吗"),
                List.of("师傅","师傅，怎么预约"),List.of("哥哥","哥哥，我想问一下怎么改期"),
                List.of("可以","可以直接用热水吗"), List.of("好","好，那明天呢"),
                List.of("哦","不这样啊！"),List.of("嗯","我没在听"),List.of("好","好，我不同意"),
                List.of("等我再听","让我再听一遍"),List.of("我在听","我听不清"),
                List.of("好","没有阳台呢"),List.of("嗯","没有鞋油怎么办？"),
                List.of("这样啊","这样啊，那我应该怎么办？"),List.of("我在听","我在听，刚才你说的能再说一遍吗？"))) {
            var t=guardedTurn(pair.get(0),pair.get(0),pair.get(0));
            expectedReply=pair.get(1);
            t.result(owner,3,1600,expectedReply,true,ReplyPolicy.intent(expectedReply));
            assertFalse(speaking,expectedReply);
            assertEquals(1,Collections.frequency(events,"floor_taken"),expectedReply);
            assertEquals(1,Collections.frequency(events,"commit"),expectedReply);
        }
    }

    @Test void aRelativeCanBeTheSubjectOfAFollowUpWhileTheAnswerIsPending() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            for (String user:List.of("妈妈觉得有点贵，还有别的办法吗？","爷爷要自己去，需要带什么？",
                    "阿姨说已经办过了，真的可以吗？","爸爸说改天，我想问一下这周是否可以。",
                    "小朋友怎么报名？","老师的票能退吗？")) {
                var wait=new OverlapFloor(this,true,true,false,true,true);
                wait.begin(true);
                voice(wait,60,1680);
                wait.hint("aside",660);
                String resolved=wait.resolve(ReplyPolicy.intent(user),user,1750,1830);
                wait.transcript(resolved,1750,true,user,1830);
                wait.hint(resolved,1750);
                assertTrue(wait.shouldTake(true,user,1750,1830),user);
            }
        }
    }

    @Test void aFamilyConversationIsNotAnEnquiryAboutSomeone() {
        for (String user:List.of("妈妈，你找到眼镜了吗？","爸，你要吃什么？","小朋友，你在干什么？",
                "老师，水放哪儿了？","阿姨说她去拿了。","弟弟要去看电影。","爸爸你准备好了吗？","我已经问过了。"))
            assertFalse(OverlapSignals.askingAboutSomeone(user),user);
    }

    @Test void aRoomConversationBeforeFirstPlaybackDoesNotTakeTheReply() {
        for (boolean prompt:List.of(false,true)) {
            speaking=onlyCue=prompt;
            for (String words:List.of("爸，饭在厨房呢。","阿梅，帮我把围巾拿来。","你把杯子放回去。")) {
                var wait=new OverlapFloor(this,true,true,false,true,true);
                wait.begin(true);
                voice(wait,120,1380);
                String hint=wait.resolve("unknown",words,1460,1520);
                wait.transcript(hint,1460,false,words,1520);
                wait.hint(hint,1460);
                assertTrue(wait.protectedSpeech(),words);
                assertFalse(wait.shouldTake(true,words,1460,1520));
                String caller="不对，我问的是这个怎么保存？";
                String revised=wait.resolve("request",caller,1680,1700);
                wait.transcript(revised,1680,true,caller,1700);
                wait.hint(revised,1680);
                assertTrue(wait.shouldTake(true,caller,1680,1700));
            }
        }
    }

    @Test void aCompletedRoomActionIsNotAnUnfinishedHandOff() {
        for (String words:List.of("小林，把围巾放到床上。","老沈，帮我把钥匙拿来。",
                "小林，把围巾","小林，把围巾放到","你能把开门的步骤再讲一遍吗？")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,120,1460);
            String hint=wait.resolve("unknown",words,1600,1660);
            wait.transcript(hint,1600,false,words,1660);
            wait.hint(hint,1600);
            assertEquals(words.endsWith("。"),wait.resumeWaitingBody(2220,1460,1920,true),words);
        }
    }

    @Test void onlyStableAndCoveredRoomSpeechCanReleaseWaitingAudio() {
        for (String words:List.of("爸，茶杯放客厅了。","爸爸。","爸，钥匙在哪儿？","老徐，你帮我把包","现在能办吗？")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,120,1380);
            String hint=wait.resolve("unknown",words,1500,1630);
            wait.transcript(hint,1500,false,words,1630);
            wait.hint(hint,1500);
            assertTrue(wait.block(1650,1380,false,true,words,1600));
            assertFalse(wait.resumeWaitingBody(2020,1380,1920,false));
            assertFalse(wait.resumeWaitingBody(2019,1380,1920,true));
            assertFalse(wait.resumeWaitingBody(2020,1380,1600,true));
            assertFalse(wait.resumeWaitingBody(2240,1580,1920,true));
            assertEquals(words.startsWith("爸，茶杯"),wait.resumeWaitingBody(2020,1380,1920,true),words);
            if (words.startsWith("爸，茶杯")) {
                assertTrue(wait.active());
                speaking=true;
                assertFalse(wait.block(2040,1380,true,true,words,1920));
                wait.hint("request",2180);
                assertTrue(wait.shouldTake(true,"先停一下",2180,2200));
            }
        }
    }

    @Test void aChangingNameCanWaitForCoverageButCannotAuthorizeAReplyOrCountAsAConfirmedAside() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,840);
            wait.transcript("unknown",740,false,"楠楠，赶紧！",860);
            voice(wait,860,1680);
            wait.transcript("unknown",1500,false,"南南，赶紧来看看。",1700);
            assertFalse(wait.shouldTake(true,"南南，赶紧来看看。",1500,1700));
            assertFalse(wait.protectedSpeech());
            voice(wait,1700,2060);
            wait.transcript("unknown",1900,false,"然然，赶紧来看看这里。",2140);
            assertFalse(wait.shouldTake(true,"然然，赶紧来看看这里。",1900,2140));
            assertFalse(wait.resumeWaitingBody(2200,2060,2100,true));
            String finalText="奶奶，赶紧来看看这里。";
            String resolved=wait.resolve("unknown",finalText,2160,2260);
            wait.transcript(resolved,2160,false,finalText,2260);
            wait.hint(resolved,2160);
            assertTrue(wait.protectedSpeech());
            assertFalse(wait.shouldTake(true,finalText,2320,2360));
        }
    }

    @Test void aNearbyCallCanSpanTheNextPendingRecognitionWithoutAllowingTheAnswerToPlay() {
        for (boolean cue:List.of(false,true)) {
            speaking=onlyCue=cue;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            int n=0;
            for (String text:List.of("别的。","静静，快点！","晶晶，快点来！","晶晶，快点来这边。")) {
                int wall=540+360*n+(n==3 ? 80 : 0);
                int through=420+360*n;
                voice(wait,n==0?60:n==3?1680:wall-340,wall);
                String hint=wait.resolve(ReplyPolicy.intent(text),text,through,wall);
                wait.transcript(hint,through,false,text,wall);
                wait.hint(hint,through);
                assertFalse(wait.shouldTake(n>0,text,through,wall),text);
                if (n==2) {
                    // 识别窗口 360 毫秒，主稿耗时超过 120 毫秒时，可能在下一份结果回来前触及通用上限。
                    voice(wait,wall+20,through+520);
                    assertFalse(wait.shouldTake(true,text,through+460,through+520),"仍在听");
                    assertFalse(wait.protectedSpeech());
                }
                n++;
            }
            voice(wait,1720,2040);
            wait.transcript("unknown",1880,false,"晶晶，快点来这边拿东西。",2050);
            assertFalse(wait.shouldTake(true,"晶晶，快点来这边拿东西。",2060,2200));
            String finalText="妹妹，快点来这边拿东西。";
            assertEquals("aside",wait.resolve(ReplyPolicy.intent(finalText),finalText,2240,2310));
        }
    }

    @Test void slowSpeakersNeedFreshGrowthInBothAddressedTranscripts() {
        for (String mode:List.of("progress","noGrowth","different","question","overdue","finished","silence")) {
            speaking=false;
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,2020);
            String before="小冯，你先帮我把包。";
            wait.transcript("unknown",1840,false,before,2020);
            voice(wait,2040,2420);
            String after=switch(mode) {
                case "noGrowth" -> before;
                case "different" -> "小魏，你先帮我把包裹。";
                case "question" -> "小冯，你先帮我把包怎么放讲清楚？";
                default -> "小冯，你先帮我把包里的。";
            };
            long at=mode.equals("overdue")?2600:2420;
            wait.transcript("unknown",mode.equals("finished")?2420:2240,false,after,at);
            assertEquals(!mode.equals("progress"),wait.shouldTake(true,after,2240,mode.equals("silence")?2820:at),mode);
            assertFalse(wait.protectedSpeech());
            assertFalse(wait.resumeWaitingBody(3350,2420,3180,true));
        }
    }

    @Test void anOpenRecipientCannotWaitIndefinitelyForAStalledRecognizer() {
        speaking=false;
        var wait=new OverlapFloor(this,true,true,false,true,true);
        wait.begin(true);
        voice(wait,60,1020);
        wait.transcript("unknown",840,false,"星星，快点！",1040);
        voice(wait,1040,1700);
        wait.transcript("unknown",1500,false,"欣欣，快点过来。",1700);
        voice(wait,1720,2040);
        assertTrue(wait.shouldTake(true,"欣欣，快点过来。",2060,2200));
    }

    @Test void aTentativeRecipientCannotHideQuestionsRevisionsOrStaleRecognition() {
        speaking=false;
        for (String mode:List.of("asked","correction","coverage","deadline","lost","terminal","reset")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,60,780);
            wait.transcript("unknown",720,false,"明明，快点！",800);
            if (mode.equals("reset")) wait.begin(true);
            voice(wait,mode.equals("reset")?60:800,1700);
            String words=switch(mode) {
                case "asked" -> "那应该怎么整理？";
                case "correction" -> "不对，我刚才说错了。";
                default -> "平平，过来一下。";
            };
            long until=switch (mode) {
                case "coverage" -> 1740;
                case "lost" -> 1140;
                default -> 1560;
            };
            long at=mode.equals("deadline")?2400L:1820L;
            String resolved=wait.resolve("unknown",words,until,at);
            wait.transcript(resolved,until,mode.equals("terminal"),words,at);
            wait.hint(resolved,until);
            assertTrue(wait.shouldTake(true,words,until,at),mode);
            assertFalse(wait.protectedSpeech(),mode);
        }
    }

    @Test void beforePlaybackARecipientFragmentWaitsButARealNewRequestDoesNot() {
        speaking=false;
        for (String words:List.of("老陈，帮我把围巾","阿梅，请你","小杨")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,120,1260);
            assertFalse(wait.shouldTake(true,words,1290,1310),words);
            assertTrue(wait.shouldTake(true,words,2600,2600));
        }
        for (String words:List.of("小朋友怎么买票？","老师，我想问一下价格","妈妈适合穿什么？","阿梅，帮我查下订单","我没有围巾怎么办")) {
            var wait=new OverlapFloor(this,true,true,false,true,true);
            wait.begin(true);
            voice(wait,120,1260);
            String hint=wait.resolve("unknown",words,1290,1310);
            wait.transcript(hint,1290,true,words,1310);
            wait.hint(hint,1290);
            assertTrue(wait.shouldTake(true,words,1290,1310),words);
        }
    }

    @Test void aNamedPersonGoingAwayIsDistinctFromAServiceRequest() {
        for (String text:List.of("阿青，你先去休息吧。","老郑你去吃午饭吧","小张，你们先去上课吧。","小马，你先去睡觉。")) {
            var f=begin();
            assertEquals("aside",f.resolve("unknown",text,1240,1240),text);
            f.hint("aside",1240);
            f.resolve("unknown",text+"我想问一下怎么改时间？",1560,1560);
            assertFalse(f.protectedSpeech(),text);
        }
        for (String text:List.of("阿明，你能先去查一下吗？","小熊去吃东西了吗？","老师，你先去说一下步骤。",
                "小齐，你先去吃饭，然后呢？","我是不是应该先去睡觉？","小杨，你帮我查下班次。","小郭，你先去休息，我要问一下。"))
            assertNotEquals("aside",begin().resolve("unknown",text,1240,1240),text);
    }

    @Test void anIncompleteDirectionIsOnlyAVetoOnClearingAudio() {
        for (String stem:List.of("小梁你先","阿明你们去","老陈你先去休","小张你先去吃")) {
            var f=new OverlapFloor(this,true,true,false,true,true);
            f.begin(true);
            voice(f,60,960);
            assertFalse(f.protectedSpeech());
            assertFalse(f.shouldTake(true,stem,960,980),stem);
            assertTrue(f.shouldTake(true,stem,2490,2500),stem);
        }
        assertFalse(OverlapSignals.waitingForRecipient("阿青，你先去查一下进度。"));
        assertFalse(OverlapSignals.waitingForRecipient("小梁你先问一下费用？"));
        assertFalse(OverlapSignals.waitingForRecipient("我想问一下，能不能先去接人？"));
    }

    @Test void aNamedListenerNeedsARealRoomActionAndMustYieldToAnExplicitQuestion() {
        for (var line:List.of("小杨","老李，帮","阿芳，帮我把围巾")) {
            assertTrue(OverlapSignals.waitingForRecipient(line),line);
            assertFalse(begin().shouldTake(true,line,960,960),line);
        }
        for (var line:List.of("小杨帮我把衣服收好","阿芳，帮我把外套拿来","老陈你把杯子放回桌上")) {
            var f=begin();
            assertEquals("aside",f.resolve("unknown",line,640,640),line);
            f.hint("aside",640);
            f.resolve("unknown",line+"，我想问一下快递怎么寄？",1220,1220);
            assertFalse(f.protectedSpeech(),line);
        }
        for (var line:List.of("小孩怎么坐车？","老人需要带什么","小狗可以直接抱上车吗？",
                "小李，麻烦你帮我查下订单","阿姨，先别说，改成一位","老王你把药放到哪儿了，怎么吃？","小朋友，把雨伞放到哪里最合适？"))
            assertFalse(OverlapSignals.waitingForRecipient(line),line);
    }

    @Test void householdCommandsNeedEvidenceAndNeverSuppressClearStopsOrCorrections() {
        for (String words:List.of("你把灯关一下","帮我把外套拿来","你把钥匙放哪里了","你们吃过饭了吗","外面有人找你")) {
            var f=begin();
            assertEquals("aside",f.resolve("unknown",words,640,640),words);
        }
        for (String words:List.of("小孩把衣服放到桌子上了","小陈，把这张发票放到哪里合适？","你能告诉我怎么开门吗","我想查订单","怎么把外套洗干净","我把灯关了怎么办","你们几点下班",
                "粗线好织吗","用长方形的纸行吗","我在听课要怎么记笔记","你把窗户关上后怎么清洗")) {
            var f=begin();
            assertEquals("unknown",f.resolve("unknown",words,640,640),words);
        }
        for (String words:List.of("先停一下","等一下","师傅，我改到下周","换成后天","不对，改成三个人")) {
            var f=begin();
            f.hint("aside",400);
            String type=f.resolve("request",words,700,700);
            f.hint(type,700);
            assertTrue(f.shouldTake(false,words,700,700),words);
        }
    }
}
