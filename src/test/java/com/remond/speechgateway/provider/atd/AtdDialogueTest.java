package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AtdDialogueTest {
    @Test void waitingAfterACompletedAnswerDoesNotAuthorizeEarlyCommitOrReviseHistory() {
        var d=new AtdDialogue(true);
        String start="天气潮湿怎么收纳衣物？";
        String next="夏天的棉衣怎么整理？";
        assertTrue(d.mayOfferCue(start));
        d.accept(d.request(start));
        assertFalse(d.mayOfferCue(next));
        d.finished(start,"洗净晾干，再装进透气的收纳袋。",false,true);
        var prior=d.request(next);
        assertEquals(-1,d.ordinaryVersion(next));
        assertTrue(d.mayOfferCue(next));
        assertTrue(d.mayOfferCue("有些地方发黄了，怎么处理？"));
        assertEquals(prior,d.request(next));
        assertEquals(-1,d.ordinaryVersion(next));
        for (String guarded:List.of("我想预约明天午餐。","那这个呢？","等等，我说错了。",
                "能帮我改到六点吗？","充电宝可以托运吗？","可以跟别人一起进去吧？","原来的呢？",
                "需要几件才行？","嗯嗯。","好的，我知道了。","麻烦继续说。","那要多少钱？"))
            assertFalse(d.mayOfferCue(guarded),guarded);
    }

    @Test void cuesDoNotOfferCertaintyAfterUnheardOrOpenAnswers() {
        String next="湿毛巾怎么晾干？";
        for (String answer:List.of("请问是指哪天？","请确认您的选择。","")) {
            var d=new AtdDialogue(true);
            d.finished("潮湿天气怎么晾衣服？",answer,false,true);
            assertFalse(d.mayOfferCue(next));
        }
        var unheard=new AtdDialogue(true);
        unheard.finished("潮湿天气怎么晾衣服？","保持通风。",false,false);
        assertFalse(unheard.mayOfferCue(next));
        var field=new AtdDialogue(true);
        field.finished("帮我改到明天可以吗？","需要进一步核实。",false,true);
        assertFalse(field.mayOfferCue(next));
        var paused=new AtdDialogue(true);
        paused.finished("潮湿天气怎么晾衣服？","保持通风。",false,true);
        paused.pause();
        assertFalse(paused.mayOfferCue(next));
    }

    @Test void anAbandonedIdeaWithANewMethodQuestionDoesNotWithdrawTheConversation() {
        for (String words:List.of("面包应该怎么切？算了，先不切，怎么放到明天？",
                "绿萝怎么移栽，算了，暂时不移，怎样修剪？","旧鞋怎么洗？算了。怎么先除尘？")) {
            var d=new AtdDialogue(true);
            d.finished("花盆怎么选？","先看它的尺寸。",false,true);
            var change=d.request(words);
            assertEquals(TurnIntent.NORMAL,change.intent());
            assertFalse(change.update().next().withdrawn());
            d.accept(change);
            d.finished(words,"先确认材质。",false,true);
            var after=d.request("放在窗边呢？");
            assertFalse(after.update().next().withdrawn());
            assertEquals(words,after.messages().get(2).get("content"));
            assertEquals(TurnIntent.CANCEL,new AtdDialogue(false).request(words).intent());
        }
    }

    @Test void aPendingReservationCannotBeReinterpretedAsAnOrdinaryChangeOfMind() {
        var d=new AtdDialogue(true);
        String book="请预约周五中午十二点四人靠窗。";
        d.accept(d.request(book));
        d.finished(book,"需要先核实。",false,true);
        assertTrue(d.request("怎么坐车？算了，怎么走回去？").update().next().withdrawn());
        assertEquals(TurnIntent.NORMAL,new AtdDialogue(true).request("怎么预订？算了，怎么取消订单？").intent());
        for (String words:List.of("算了。","怎么洗？算了。",
                "怎么保存？算了，我的密码怎么查？","怎么刷卡？算了，怎么转账？","怎么用？算了，不用讲了。"))
            assertEquals(TurnIntent.CANCEL,new AtdDialogue(true).request(words).intent(),words);
    }

    @Test void afterACompleteExplanationShortAcknowledgementsNeedNoNewAnswer() {
        var d=new AtdDialogue(true);
        d.finished("请教一下怎么收纳鞋子？","洗净晾干后放进干燥的鞋盒。",false,true);
        for (String line:List.of("嗯，知道了。","这个，好的。","明白了。","哦，原来如此。","这个呢？对，好。","嗯嗯，好行。"))
            assertTrue(d.closingReaction(line),line);
        for (String line:List.of("那这个呢？","那个呢？好的。","那个呢？","然后呢。","好。","哦，那好在哪。","这个很好的。",
                "我就选好的。","我想要这个。","你觉得是好的？","哦，等一等。","就这样改。","嗯，不对。","好，我还有个问题。"))
            assertFalse(d.closingReaction(line),line);
        assertEquals(1,d.request("怎样照顾幼苗？").messages().stream().filter(m->m.get("role").equals("user")).count());
    }

    @Test void aReplyToAQuestionOrAnInterruptedExplanationIsNeverSilenced() {
        for (String reply:List.of("是否要查询？","请提供姓名。","你看这样可以吗","您看这两个方案行吗？","")) {
            var d=new AtdDialogue(true);
            d.finished("怎么挑背包？",reply,false,true);
            assertFalse(d.closingReaction("好的。"),reply);
        }
        var cut=new AtdDialogue(true);
        cut.finished("收纳箱要选多大？","先量好柜子。",true,true);
        assertFalse(cut.closingReaction("好的。"));
        var task=new AtdDialogue(true);
        String user="想预约下周三中午的包厢。";
        task.accept(task.request(user));
        task.finished(user,"您想约下周三中午。",false,true);
        assertFalse(task.closingReaction("好的。"));
    }

    @Test void onlyAnAudibleCutCanQualifyEvenWithoutASentenceReceipt() {
        var d=new AtdDialogue();
        d.finished("解释一下什么是光合作用？","",true,true);
        var question=d.request("那么在夜间也能发生吗？");
        assertTrue(d.interruptedAfterAudio(question));
        assertEquals(1,question.messages().size());
        assertEquals("解释一下什么是光合作用？",question.messages().get(0).get("content"));
        assertTrue(d.interruptedAfterAudio(d.request("那么在夜间也能发生吗？")));
        for (String text:java.util.List.of("继续说吧","对了，问一下天气","改成星期三","算了","等等")) {
            assertFalse(d.interruptedAfterAudio(d.request(text)),text);
        }
        d.accept(question);
        assertFalse(d.interruptedAfterAudio(question));
        d.finished("那么在夜间也能发生吗？","还需要光照。",true,true);
        var next=d.request("那室内的灯可以吗？");
        assertTrue(d.interruptedAfterAudio(next));
        assertEquals("还需要光照。",next.messages().get(next.messages().size()-1).get("content"));
    }

    @Test void noAudioFillersNormalCompletionOrBookingNeverQualify() {
        for (boolean cut:new boolean[]{true,false}) {
            var d=new AtdDialogue();
            d.finished("我还没说完","",cut,false);
            assertFalse(d.interruptedAfterAudio(d.request("还有什么要注意的？")));
            d.finished("能再讲讲吗","好的。",true,false);
            assertFalse(d.interruptedAfterAudio(d.request("什么时候开始？")));
            d.finished("说明原因","原因很简单。",false,true);
            d.pause();
            assertFalse(d.interruptedAfterAudio(d.request("具体呢？")));
        }
        var b=new AtdDialogue();
        var q=b.request("我想预约明天下午三点两位");
        b.accept(q);
        b.finished("我想预约明天下午三点两位","请核对。",true,true);
        assertFalse(b.interruptedAfterAudio(b.request("刚才是多少人？")));
    }

    @Test void switchingDropsTheUnansweredRequestAndOnlyCommitsOnce() {
        var d=new AtdDialogue();
        d.finished("previous","sent.",false);
        d.finished("obsolete request","",true);
        var next=d.request("By the way, can we discuss something else?");
        assertEquals(TurnIntent.SWITCH,next.intent());
        assertEquals(2,next.messages().size());
        assertFalse(next.messages().toString().contains("obsolete"));
        assertEquals(3,d.request("What about those?").messages().size());
        var reference=d.request("By the way, how do I train them?");
        assertEquals(TurnIntent.FOLLOW_UP,reference.intent());
        assertEquals(3,reference.messages().size());
        d.accept(next);
        d.finished("new topic","yes",false);
        assertFalse(d.request("and?").messages().toString().contains("obsolete"));
        assertThrows(IllegalStateException.class,()->d.accept(next));
    }

    @Test void statusAndNegatedCancellationDoNotEraseAnExistingBooking() {
        for (String question:List.of("预约已经取消了吗？","你是不是把预约给我取消了？",
                "我不取消了","别再帮我撤销预约","不是要取消预约","请先不要取消订单",
                "Don't cancel my reservation.")) {
            var d=new AtdDialogue();
            String booking="请帮我预约周六下午三点四个人靠窗。";
            var first=d.request(booking);
            d.accept(first);
            d.finished(booking,"需要核实。",true);
            var query=d.request(question);
            assertNotEquals(TurnIntent.CANCEL,query.intent(),question);
            var next=query.update().next();
            assertTrue(next.booking(),question);
            assertFalse(next.withdrawn(),question);
            assertFalse(next.fields().isEmpty(),question);
            assertEquals(first.update().next().fields(),next.fields(),question);
            d.accept(query);
            d.finished(question,"没有收到办理结果。",false);
            assertTrue(d.request("原来是什么时间？").messages().toString().contains(booking),question);
        }
    }

    @Test void explicitCancellationStillSupersedesAnEarlierInstructionToKeepTheBooking() {
        var d=new AtdDialogue();
        var first=d.request("帮忙订位，周五下午三点四个人。");
        d.accept(first);
        d.finished("周五下午三点四个人。","您说的是周五。",false);
        var cancel=d.request("不要取消了，等等，还是帮我取消吧。");
        assertEquals(TurnIntent.CANCEL,cancel.intent());
        assertTrue(cancel.update().next().withdrawn());
        assertTrue(cancel.update().next().fields().isEmpty());
        d.accept(cancel);
        assertTrue(d.request("重新开始").messages().isEmpty());
    }

    @Test void correctionUsesOnlySentHistoryAndNegationCannotCancel() {
        var d=new AtdDialogue();
        d.finished("周三下午三点订位","我来核对。",true);
        var next=d.request("改周四，时间不变");
        assertEquals(TurnIntent.CORRECTION,next.intent());
        assertEquals("我来核对。",next.messages().get(1).get("content"));
        assertEquals(TurnIntent.SWITCH,d.request("先问一下地址").intent());
        assertEquals(TurnIntent.CANCEL,d.request("算了，不约了").intent());
        assertNotEquals(TurnIntent.CANCEL,d.request("不要取消预约").intent());
        assertNotEquals(TurnIntent.CANCEL,d.request("I will never forget that.").intent());
        assertEquals(TurnIntent.CANCEL,d.request("No, please cancel it.").intent());
        assertEquals(TurnIntent.PAUSE,d.request("等一下！").intent());
        assertEquals(TurnIntent.RESUME,d.request("好，继续说吧").intent());
        assertEquals(TurnIntent.CORRECTION,d.request("Make it Thursday instead").intent());
        assertEquals(TurnIntent.SWITCH,d.request("Can we talk about cars instead?").intent());
    }

    @Test void audibleButInterruptedListDoesNotCompeteWithSpecificChoice() {
        var d=new AtdDialogue();
        String question="周末要带两个孩子去露营，需要准备哪些物品？";
        d.finished(question,"",true,true);
        var choice=d.request("帐篷选隧道式还是圆顶式更好？");
        assertEquals(TurnIntent.FOLLOW_UP,choice.intent());
        assertEquals(1,choice.messages().size());
        assertEquals("周末要带两个孩子去露营",choice.messages().get(0).get("content"));
        // 同一轮改口、要求继续、未收到整句的空答和需要指代时，原问题必须还在。
        for (String next:java.util.List.of("继续说吧","那我选这个还是那个？","还要准备什么？","帐篷改成四人用的")) {
            assertEquals(question,d.request(next).messages().get(0).get("content"));
        }
        var silent=new AtdDialogue();
        silent.finished(question,"",true,false);
        assertEquals(question,silent.request("帐篷选隧道式还是圆顶式更好？").messages().get(0).get("content"));
    }

    @Test void neverDropPriorConstraintsOrACompletedSentenceToFocusAChoice() {
        var d=new AtdDialogue();
        String next="雨衣买长款还是短款？";
        d.finished("我们准备旅行，需要准备哪些防寒物品？","",true,true);
        assertEquals("我们准备旅行，需要准备哪些防寒物品？",d.request(next).messages().get(0).get("content"));
        d.finished("明天去山区，需要注意什么？","注意保暖。",true,true);
        assertEquals("明天去山区，需要注意什么？",d.request(next).messages().get(1).get("content"));
        assertEquals("注意保暖。",d.request(next).messages().get(2).get("content"));
    }

    @Test void draftCannotCommitAcrossStateRevisionOrConversation() {
        var a=new AtdDialogue();
        var b=new AtdDialogue();
        a.finished("Monday","All right.",false);
        var draft=a.request("Tuesday");
        a.pause();
        assertThrows(IllegalStateException.class,()->a.accept(draft));
        assertTrue(b.request("and?").messages().isEmpty());
        for(int i=0;i<14;i++) a.finished("tenant "+i,"sent",false);
        assertEquals(20,a.request("go on").messages().size());
    }

    @Test void pausesOnlyWhenTheStatedReasonEndsInAnExplicitStop() {
        for (String text:List.of("手机响了，先停下。","外面有声音先别讲","我接个电话，稍等一下！","门铃响了请暂停。","这边有杂音，你先停一下"))
            assertEquals(TurnIntent.PAUSE,TurnIntent.of(text,true),text);
        for (String text:List.of("为什么手机响了？","外面有声音，你听到了吗？","我接个电话，先帮我查订单",
                "暂停后如何继续","先暂停预约，帮我查时间","他说手机响了先停下是什么意思？","先别说了，我想问个问题"))
            assertNotEquals(TurnIntent.PAUSE,TurnIntent.of(text,true),text);
    }

    @Test void comparativeQuestionsAreNotSlotCorrections() {
        for (String question:List.of("为什么地球是圆的不是方的？","这是不是更方便？","你为什么认为这是猫而不是狗？")) {
            assertEquals(TurnIntent.NORMAL,TurnIntent.of(question,false));
            assertEquals(TurnIntent.FOLLOW_UP,TurnIntent.of(question,true));
        }
        for (String correction:List.of("不是六点，是七点。","我说的不是这个。","是不是该改到周三？","为什么不是明天？请改成明天。"))
            assertEquals(TurnIntent.CORRECTION,TurnIntent.of(correction,true));
    }
    @Test void missingCompleteSentenceDoesNotBorrowAnEarlierAnswerOrMutateTheDialogue() {
        var d=new AtdDialogue();
        d.finished("推荐两本书。","《甲》和《乙》。",false,true);
        d.finished("再给我推荐一本。","",true,true);
        var request=d.request("那本讲什么？");
        var data=new java.util.HashMap<String,Object>();
        data.put("text","那本讲什么？");
        d.describe(data,request);
        assertFalse(data.containsKey("answer_unfinished"));
        data.put("flow_aware",true);
        d.describe(data,request);
        assertEquals(true,data.get("answer_unfinished"));
        assertEquals(List.of("user","assistant","user"),request.messages().stream().map(m->m.get("role")).toList());
        var policy=new com.remond.speechgateway.provider.atd.policy.ReplyPolicy("用中文自然回答。",true);
        var plan=policy.plan(data);
        assertTrue(plan.localReply().contains("您指的是哪一个"));
        assertEquals(request,d.request("那本讲什么？"));
        d.accept(request);
        d.finished("那本讲什么？","您指的是哪一个？",false,true);
        var next=new java.util.HashMap<String,Object>();
        next.put("flow_aware",true);
        d.describe(next,d.request("换个话题。"));
        assertFalse(next.containsKey("answer_unfinished"));
    }

    @Test void spokenOptionsCanCauseClarificationButNeverBecomeTheCallersChoice() {
        var d=new AtdDialogue();
        d.finished("推荐两部作品。","《春天》和《山河》。",true,true);
        var data=new java.util.HashMap<String,Object>();
        data.put("text","它讲什么？");
        data.put("flow_aware",true);
        d.describe(data,d.request("它讲什么？"));
        var policy=new com.remond.speechgateway.provider.atd.policy.ReplyPolicy("自然口答。",true);
        assertEquals("您指的是哪一个？",policy.plan(data).localReply());
        assertFalse(data.containsKey("answer_unfinished"));
    }

    @Test void aRetractedRevisionIsNotSavedAsABookingPreferenceOrSentOnTheNextTurn() {
        var p=new ReplyPolicy("用来电人的语言自然口答。",true,true);
        String original="我的预约是周二上午十点，两位，靠窗，我想了解怎么改时间。";
        String change="改到明天吧，不，先不改了，我只问流程。";
        for (boolean enabled:List.of(true,false)) {
            var d=enabled ? new AtdDialogue(true) : new AtdDialogue();
            d.accept(d.request(original));
            d.finished(original,"可以联系门店。",false);
            var revision=d.request(change);
            var fields=revision.update().next().fields();
            assertEquals(enabled ? "周二":"明天",fields.get("day").value());
            assertEquals("上午十点",fields.get("time").value());
            assertEquals("两位",fields.get("party").value());
            assertEquals("靠窗",fields.get("seat").value());
            d.accept(revision);
            d.finished(change,"可以联系门店改到明天。",false);
            var data=new HashMap<String,Object>();
            data.put("flow_aware",enabled);
            data.put("text","那我需要提供什么资料？");
            d.describe(data,d.request("那我需要提供什么资料？"));
            assertTrue(data.get("history").toString().contains(change));
            var messages=p.plan(data).messages().toString();
            assertEquals(!enabled,messages.contains("明天"));
            assertTrue(messages.contains("周二"));
            assertEquals("后天",d.request("明天不改了，还是改到后天。").update().next().fields().get("day").value());
        }
    }
}
