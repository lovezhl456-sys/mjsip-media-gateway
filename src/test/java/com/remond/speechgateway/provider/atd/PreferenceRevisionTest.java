package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PreferenceRevisionTest {
    private final AtdDialogue d=new AtdDialogue(true);
    private final ReplyPolicy p=new ReplyPolicy("用中文回答。",false,false);

    private TaskState advance(String line) {
        var r=d.request(line);
        d.accept(r);
        d.finished(line,"",true,false);
        return r.update().next();
    }

    private ReplyPolicy.Plan plan(String text) {
        var data=new HashMap<String,Object>();
        data.put("text",text);
        data.put("flow_aware",true);
        d.describe(data,d.request(text));
        return p.plan(data);
    }

    @Test void anEnquiryNeverSelectsItsDestination() {
        var first=advance("想把周一下午三点的预约改到星期五，怎么办？");
        assertEquals("周一",first.fields().get("day").value());
        assertEquals("下午三点",first.fields().get("time").value());
        assertTrue(first.history().retired().isEmpty());
        var lookup=plan("那先不改了，如何查看原来预约的日期？");
        assertTrue(lookup.localReply().contains("查看预约详情"),lookup.localReply());
        var after=advance("那先不改了，如何查看原来预约的日期？");
        assertEquals(first.fields(),after.fields());
        assertTrue(after.history().retired().contains("星期五"));
        assertFalse(plan("还要什么材料？").messages().toString().contains("星期五"));
    }

    @Test void selfServiceIsSeparateFromActionAndScope() {
        assertFalse(plan("我能自己查到原时间吗？").localReply().contains("预约详情"));
        advance("想把之前的预订换成四位，怎么操作？");
        for (var query:List.of("我能自己查到原人数吗？","暂不换了，我在哪查看原有的预订记录？",
                "请问如何自己查看原来的时间？","先不动了，我可以自行查询原预订详情吗？")) {
            var answer=plan(query).localReply();
            assertTrue(answer.contains("查看预约详情"),query+answer);
            assertFalse(answer.contains("四位"));
        }
        for (var query:List.of("你能帮我查一下原来时间吗？","我能自己查到原时间吗？顺便给我取消。",
                "我能自己查到原时间吗？把验证码念给我。","我能自己查到原订单吗？",
                "先不调整，看看是否改成功了。","我朋友能看原来时间吗？","重复我能自己查到原时间吗？"))
            assertFalse(plan(query).localReply().contains("查看预约详情"),query);
    }

    @Test void anUnacceptedProposalDoesNotConsumeAnUndo() {
        advance("预约周三五点，两位，靠窗。");
        var current=advance("调整到六点。");
        var proposal=advance("我想改到八点，需要怎么操作？");
        assertEquals(current.fields(),proposal.fields());
        assertEquals(current.fields(),advance("先不换了。").fields());
        var undo=advance("撤回刚才的时间修改。");
        assertEquals("五点",undo.fields().get("time").value());
        assertEquals("靠窗",undo.fields().get("seat").value());
    }

    @Test void anExplicitDecisionIsAllowedAfterARefusal() {
        advance("预约周五，两位。");
        advance("如果换到明天怎么办？");
        var refusal=advance("暂时不调整了。");
        assertEquals("周五",refusal.fields().get("day").value());
        assertTrue(refusal.history().retired().contains("明天"));
        var yes=advance("我决定改到明天。");
        assertEquals("明天",yes.fields().get("day").value());
        assertFalse(yes.history().retired().contains("明天"));
        advance("改成四位怎么操作？");
        assertTrue(advance("取消我的预约。").fields().isEmpty());
        assertFalse(advance("先不换了。").history().retired().contains("四位"));
    }

    @Test void questionScopeDoesNotRewriteHistory() {
        advance("预约周一上午八点，两位。");
        assertEquals("四位",advance("我决定改成四位，怎么付款？").fields().get("party").value());
        advance("想换成六位，怎样办理？");
        var other=advance("人数先不改，座位换成靠窗。");
        assertEquals("四位",other.fields().get("party").value());
        assertEquals("靠窗",other.fields().get("seat").value());
        assertEquals("六位",advance("人数还是换成六位。").fields().get("party").value());
    }

    @Test void methodAndScopeBeforeOrAfterTheNewCondition() {
        var active=advance("预约星期一八点，四位。");
        for (String question:List.of("请问如何把预订改到周六上午九点？","我想换到下周三，需要办哪些手续？",
                "换成三位会另外收费吗？","调整到周二下午，怎么操作？","怎样将人数改为两位？"))
            assertEquals(active.fields(),d.request(question).update().next().fields(),question);
        advance("如何把预约改到明天十点？");
        var state=advance("先不要调整了。");
        assertEquals(active.fields(),state.fields());
        assertTrue(state.history().retired().containsAll(List.of("明天","十点")));
        assertEquals("两位",advance("我决定改成两位，怎么操作？").fields().get("party").value());
    }

    @Test void aCalendarQuestionAfterUndoKeepsTheSpokenWeekdayAndChangesNothing() {
        advance("我想预定星期六下午两点，三位。");
        advance("改到星期天上午九点。");
        var before=advance("刚才的改动撤回。").fields();
        advance("我只想知道改期流程。");
        String ask="之前说过的日期是几月几号？";
        var a=plan(ask);
        assertTrue(a.localReply().contains("星期六"),a.localReply());
        assertFalse(a.localReply().contains("星期天"));
        assertTrue(a.messages().isEmpty());
        assertEquals(before,advance(ask).fields());
        var b=plan("能确认预约成功了吗？");
        assertFalse(b.localReply().contains("星期六"));
    }

    @Test void aWeekdayCannotDonateItsNumberToAnHourOrAParty() {
        for (String day:List.of("下周三","星期一","周六","礼拜四","本周二","周五","周日")) {
            for (String clock:List.of("两点","九点半","十一点","17:30")) {
                var line="预订"+day+clock+"五位靠窗。";
                var slots=d.request(line).update().next().fields();
                assertEquals(day,slots.get("day").value(),line);
                assertEquals(clock,slots.get("time").value(),line);
                assertEquals("五位",slots.get("party").value(),line);
            }
            var slots=d.request("预约"+day+"三个人，时间稍后说。").update().next().fields();
            assertEquals(day,slots.get("day").value());
            assertEquals("三个人",slots.get("party").value());
            assertFalse(slots.containsKey("time"));
        }
    }

    @Test void keepingOrUndoingAnAdjacentChangeMustStillRetainIndependentFields() {
        advance("我想定做星期二八点半三位靠窗。");
        advance("调整到下周五十点两位。");
        var s=advance("我撤回对日期的改动。").fields();
        assertEquals("星期二",s.get("day").value());
        assertEquals("十点",s.get("time").value());
        assertEquals("两位",s.get("party").value());
        assertEquals("靠窗",s.get("seat").value());
    }

    @Test void disabledContextRetainsTheNormalGenerationRouteForAnEdit() {
        var fields=Map.of("booking",true,"fields",Map.of("day","周六","time","中午十二点","party","三位"));
        var r=p.plan(Map.of("text","日期改为周六。","transition","correction","constraints",fields));
        assertTrue(r.localReply().isEmpty());
        assertFalse(r.messages().isEmpty());
    }

    @Test void aNumberWithoutAnHourOrUnitCannotReplaceKnownTimeOrParty() {
        advance("想约下周三下午五点，两位。");
        for (var tail:List.of("换到下周五七。","日期改为星期一，3。","改到明天十。","改到周一吧。")) {
            var q=plan(tail);
            assertTrue(q.localReply().contains("下午五点"),tail+" "+q.localReply());
            assertTrue(q.localReply().contains("两位"),tail);
            assertTrue(q.localReply().contains("吗"),tail);
            assertTrue(q.messages().isEmpty(),tail);
        }
        assertEquals("下午五点",advance("改为下周日六。").fields().get("time").value());
        assertEquals("下午七点",advance("改到七点。").fields().get("time").value());
        for (String x:List.of("换到周四七点。","改成周日四个人。","要是换到下周六，贵吗？","日期改成周五，给我留位行吗？"))
            assertFalse(plan(x).localReply().contains("仍按下午"),x);
    }

    @Test void aReturnToABookingDoesNotRequireTheCallerToRestateTheKnownTime() {
        advance("预订下周一晚上八点，共三位。");
        advance("换个话题，先问儿童游乐区。");
        advance("那个地方周四休息吗？");
        String value=plan("回到之前的预订，人数换成六位。").localReply();
        for (String field:List.of("六位","下周一","晚上八点")) assertTrue(value.contains(field),value);
        assertFalse(value.contains("周四"));
        assertFalse(plan("回到预订，人数改成六位，费用多少？").localReply().contains("其他要求还是"));
        assertFalse(plan("先别回到预订，人数改到六位。").localReply().contains("其他要求还是"));
        assertTrue(advance("回到之前的预订，人数换成六位。").fields().get("party").value().equals("六位"));
    }

    @Test void seatingIntentRequiresAnEntireSpokenSetAndDoesNotAuthorizeATransaction() {
        for (String q:List.of("我想定做周四晚上七点三人靠窗。","要定下周五十二点四位。",
                "我想定座，明天中午十一点，七个人。")) {
            var update=d.request(q).update();
            assertTrue(update.visible(),q);
            assertTrue(update.next().fields().keySet().containsAll(List.of("day","time","party")),q);
            assertFalse(plan(q).localReply().contains("已预订"),q);
        }
        for (String q:List.of("我想定做一个四人沙发。","我要定一个明天的闹钟。","我想定做明天十二点取的七人蛋糕。",
                "我想定明天中午一点四位数的密码。","如果我要定做周六九点两人用的桌子呢？"))
            assertFalse(d.request(q).update().visible(),q);
        advance("我想定做下周一下午四点四位靠走道。");
        advance("日期调整到周二。");
        assertEquals("下周一",advance("只撤回上次日期的改动。").fields().get("day").value());
    }

    @Test void newTimeAfterAWithdrawalIsNotARequestForThePreviousReceipt() {
        advance("预约周四下午四点，七位，包间。");
        advance("这次不订了。");
        advance("现在取消成功了吗？");
        for (String text:List.of("我要重新定做，明天晚上七点。","重新订座，周二中午十二点。")) {
            var reply=plan(text);
            assertTrue(reply.localReply().contains("点"),text+reply.localReply());
            assertFalse(reply.localReply().matches(".*(?:七位|包间|周四).*"));
            assertTrue(reply.localReply().contains("吗"));
            assertTrue(reply.messages().isEmpty());
        }
        assertFalse(d.request("我想重新定做一张周日送到的床。").update().visible());
        assertFalse(d.request("你没有帮我重新定做吧？").update().visible());
    }

    @Test void actualDateRequiresEvidenceBeyondOralPreferences() {
        advance("预约周三上午八点，六位。");
        advance("如果换到下周二要加钱吗？");
        for (String q:List.of("目前订的是哪一天？","那实际预约日期是几号？","现在约在哪天？")) {
            String reply=plan(q).localReply();
            assertTrue(reply.contains("日期") && reply.contains("核实"),reply);
            assertFalse(reply.contains("周三") || reply.contains("周二"));
        }
        assertFalse(plan("我提过的日期是哪天？").localReply().contains("实际预约日期"));
    }

    @Test void aReferenceToEarlierSpeechIsNotATopicChange() {
        advance("想预约周二下午三点，三位。");
        advance("挪到周末，先改到周六。");
        advance("撤回日期的修改。");
        for (String query:List.of("我原先说哪个日子来着？","先前我最先说的是几点？","原先问的有几位？")) {
            var request=d.request(query);
            assertNotEquals(TurnIntent.SWITCH,request.intent(),query);
            assertTrue(request.update().visible(),query);
            assertEquals("周二",request.update().next().fields().get("day").value());
            assertFalse(plan(query).messages().stream().anyMatch(t->t.get("content").contains("周六")));
        }
    }

    @Test void unqualifiedClockEditsInheritThePeriodOnlyForTwelveHourTimes() {
        advance("订位，明天下午两点，五个人。");
        for (String word:List.of("换到","调整到","挪到","更正为","改成")) {
            var result=d.request("那就"+word+"三点半吧。");
            assertEquals("下午三点半",result.update().next().fields().get("time").value(),word);
            assertEquals("下午两点",d.request("假如"+word+"四点半可以吗？").update().next().fields().get("time").value());
        }
        assertEquals("十九点",advance("改为十九点。").fields().get("time").value());
        assertEquals("下午两点",advance("撤回时间的更改。").fields().get("time").value());
        assertEquals("上午九点",advance("换到上午九点。").fields().get("time").value());
    }

    @Test void aSideConversationCannotRewriteAPendingReservationOrLeakIntoTheReturn() {
        advance("想预约下周四上午八点，两位，靠门。");
        String another="我们先谈点别的，周六户外怎么拍照？";
        var request=d.request(another);
        assertEquals(TurnIntent.SWITCH,request.intent());
        assertFalse(request.update().visible());
        assertEquals("下周四",request.update().next().fields().get("day").value());
        advance(another);
        assertFalse(d.request("那上午十点呢？").update().visible());
        assertFalse(plan("那上午十点呢？").messages().stream().anyMatch(v->v.get("content").contains("靠门")));
        advance("那上午十点呢？");
        String back="回到刚才的预约，把人数改成四位。";
        assertFalse(plan(back).messages().stream().anyMatch(v->v.get("content").contains("拍照")));
        var booking=advance(back);
        assertFalse(booking.suspended());
        assertEquals("下周四",booking.fields().get("day").value());
        assertEquals("上午八点",booking.fields().get("time").value());
        assertEquals("四位",booking.fields().get("party").value());
    }

    @Test void fullyAccountedPreferencesCanBeCheckedWithoutAnExternalDraft() {
        advance("我想预订星期天下午五点，三人，靠走道。");
        String edit="日期换成下周五，人数调整到八位。";
        var preview=plan(edit);
        assertTrue(preview.messages().isEmpty());
        for (String value:List.of("下周五","下午五点","八位","靠走道"))
            assertTrue(preview.localReply().contains(value),preview::localReply);
        assertTrue(plan("我刚刚说的要求有哪些？").localReply().contains("三人"));
        advance(edit);
        String seat=plan("桌位换成包间。").localReply();
        assertTrue(seat.startsWith("您希望改为包间。"),seat);
        assertTrue(seat.contains("八位"),seat);
        advance("桌位换成包间。");
        advance("只撤回人数的改动。");
        String reply=plan("现在，我提到的安排是什么呢？").localReply();
        for (String value:List.of("下周五","下午五点","三人","包间","意向"))
            assertTrue(reply.contains(value),reply);
        assertFalse(reply.contains("八位"));
    }

    @Test void refuseToShortCircuitIncompleteOrUnrepresentedPreferences() {
        advance("我想预订礼拜六上午十点，七位，靠门。");
        for (String q:List.of("假如改到周日，手术室开放吗？","位置改成包间，费用呢？","把人数改成靠窗。",
                "座位改成窗边还是包间？","我说的要求是什么，能保证吗？","请原样复述我提出的计划。",
                "我们说的安排是什么，请翻译成英语。","那现在订好的是哪天？"))
            assertFalse(plan(q).localReply().matches(".*(?:意向是|其他要求还是|希望改为).*"),q);
        advance("还要准备一把儿童椅。");
        assertTrue(plan("我提到的安排是什么？").localReply().isBlank());
        for (int i=0;i<11;i++) advance("把座位换成靠窗。");
        assertTrue(plan("我说过的计划是什么？").localReply().isBlank());
    }

    @Test void alteredPreferencesCannotBeClaimedAfterCancellationOrChangeOfTopic() {
        advance("预定明天中午一点，两人，靠窗。");
        advance("先问另一个问题，爬山要带什么？");
        assertFalse(plan("我说的安排是什么？").localReply().contains("中午一点"));
        advance("不订了，取消这次预约。");
        assertFalse(plan("我刚才说的计划是什么？").localReply().contains("中午一点"));
    }

    @Test void separateQuestionsFromDecisionsIncludingTheFirstRequest() {
        var first=advance("假如预约周一下午两点，餐厅会另收费吗？");
        assertTrue(first.fields().isEmpty());
        advance("我想预约周三上午八点，三位。");
        var q="如果换到星期五，费用如何计算？";
        var request=plan(q);
        assertTrue(request.messages().stream().anyMatch(m->m.get("content").contains(q)));
        assertFalse(request.messages().getFirst().get("content").contains("核对当前预约意向"));
        assertEquals("周三",advance(q).fields().get("day").value());
        assertEquals("周六",advance("如果还有位置，那就改成周六。").fields().get("day").value());
    }

    @Test void scopedUndoIsImmutableUntilCommitAndDoesNotPopAnotherField() {
        advance("我想预约周三上午九点，三位，靠门。");
        advance("改到周四，一共五位。");
        advance("改成七位。");
        var draft=d.request("撤销人数变更。");
        assertEquals("五位",draft.update().next().fields().get("party").value());
        assertEquals("七位",d.request("确认一下。").update().next().fields().get("party").value());
        assertEquals("周三",advance("只撤回日期调整。").fields().get("day").value());
        assertThrows(IllegalStateException.class,()->d.accept(draft));
        var after=advance("撤回上次的改动。");
        assertEquals("五位",after.fields().get("party").value());
        assertEquals("三位",advance("人数恢复到原来的。").fields().get("party").value());
        assertTrue(plan("那要带身份证吗？").messages().stream()
                .noneMatch(x->x.get("content").matches("(?s).*(七位|五位|周四).*")));
        assertEquals("周四",advance("还是周四。").fields().get("day").value());
        assertFalse(d.request("核对一下。").update().next().history().retired().contains("周四"));
    }

    @Test void repeatedDigitsAndWeekdayAliasesAreNotFurtherEdits() {
        advance("我想预约周三上午九点，三位。");
        advance("改到周四上午十点，四位。");
        advance("是的，星期四上午10点，4个人。");
        var actual=advance("撤回上次的改动。");
        assertEquals("周三",actual.fields().get("day").value());
        assertEquals("上午九点",actual.fields().get("time").value());
        assertEquals("三位",actual.fields().get("party").value());
        assertTrue(plan("如何查询费用？").messages().stream()
                .noneMatch(x->x.get("content").matches("(?s).*(星期四|周四|4个人|四位|十点|10点).*")));
    }

    @Test void sameHourWithImplicitPeriodAndPartialUndoKeepTheOtherChange() {
        advance("预约后天下午三点，两人。");
        advance("改成下午四点。");
        advance("四点，换成五人。");
        var after=advance("只撤销时间变更。");
        assertEquals("下午三点",after.fields().get("time").value());
        assertEquals("五人",after.fields().get("party").value());
    }

    @Test void aNewHalfHourIsNotAReplayOfTheSupersededWholeHour() {
        advance("预约周四下午三点。");
        advance("改成下午三点半。");
        var q=plan("提前多久到比较好？");
        String line="下午三点半的话，建议提前十分钟到。";
        assertEquals(line,String.join("",q.approved(line,true,false)));
        assertFalse(String.join("",q.approved("按下午三点的计划。",true,false)).contains("下午三点的"));
    }

    @Test void aWithdrawnHalfHourCannotReappearInDigitalNotation() {
        advance("我想预约下午四点。");
        advance("改成下午三点半吧。");
        advance("撤回上次的改动。");
        var q=plan("提前多久到比较好？");
        assertFalse(String.join("",q.approved("按下午3:30到就可以。",true,false)).contains("3:30"));
        assertTrue(q.messages().stream().noneMatch(m->m.get("content").contains("三点半")));
    }

    @Test void anExplicitAfternoonAlsoCoversA24HourRestatementButNotAMorning() {
        advance("我想预约周五下午四点。");
        advance("改成下午三点半。");
        advance("是的，15:30。");
        var revised=advance("撤回上次的改动。");
        assertEquals("下午四点",revised.fields().get("time").value());
        var request=plan("还有什么要准备的？");
        assertFalse(String.join("",request.approved("请在15:30到。",true,false)).contains("15:30"));
        String independent="上午三点半建议先核对营业时间。";
        assertEquals(independent,String.join("",request.approved(independent,true,false)));
    }

    @Test void partyNegationUnderAnAliasNeedsNewEvidence() {
        advance("帮我预约周四，四位。");
        var next=advance("不再是4个人。");
        assertFalse(next.fields().containsKey("party"));
        assertTrue(next.pending().contains("party"));
    }

    @Test void aDistinctWeekIsNeverSuppressedAsAnOldWeekday() {
        advance("我想预约周四。");
        advance("改到下周四。");
        var q=plan("那需要我再做什么？");
        String answer="下周四的话，建议先查一下是否开放。";
        assertEquals(answer,String.join("",q.approved(answer,true,false)));
    }

    @Test void genuineStatusNeedsProofEvenIfARequestedTimeExists() {
        advance("我想订座，星期天下午四点。");
        for (String q:List.of("现在约好的是哪天？","目前订的是几点？","实际预约时间是几号？")) {
            var reply=plan(q);
            assertTrue(reply.localReply().contains("核实") || reply.localReply().contains("办理结果"),q);
        }
        assertFalse(plan("那我想订的时间呢？").localReply().contains("核实"));
    }

    @Test void aPeriodSurvivesOtherFieldsAndCanBeRestoredIndependently() {
        advance("想预约周二上午八点，四位。");
        advance("换到晚上。");
        advance("人数改为三位。");
        assertEquals("晚上九点半",advance("九点半。").fields().get("time").value());
        var undo=advance("撤销刚才的时间改动。");
        assertTrue(undo.pending().contains("time"));
        assertEquals("晚上七点",advance("那就七点。").fields().get("time").value());
        advance("撤销时间的更改。");
        var first=advance("再撤销上次的时间修改。");
        assertEquals("上午八点",first.fields().get("time").value());
        assertEquals("三位",first.fields().get("party").value());
    }

    @Test void periodAloneIsAnEditAndNeverOverridesAnExplicitFullTime() {
        advance("想预约周四上午九点，三位。");
        advance("时段改成下午。");
        advance("改到晚上。");
        advance("撤回时间的修改。");
        assertEquals("下午四点",advance("四点。").fields().get("time").value());
        advance("换到早上。");
        assertEquals("16:30",advance("改为16:30。").fields().get("time").value());
        advance("换到中午。");
        assertEquals("晚上七点",advance("晚上七点。").fields().get("time").value());
    }

    @Test void proposedTermsInAQuestionAreNotSilentEdits() {
        var original=advance("预约下周二下午四点，三位，靠里面。");
        for (var q:List.of("我想了解换成五位需要重新排队吗？","先问一下，改到周日要收费吗？",
                "窗边会比较冷吗？","周四还开门吗？")) {
            assertEquals(original.fields(),advance(q).fields(),q);
            assertFalse(d.request("核对一下刚才的条件。").update().next().suspended());
        }
        assertEquals("周四",advance("日期改为周四，价格怎么算？").fields().get("day").value());
    }

    @Test void deniedChangesDoNotLeakAndDoNotConsumeTheUndoStack() {
        advance("我想预约周日上午九点，三位。");
        advance("日期换到周二。");
        String no="先别把日期改成周五。";
        assertFalse(plan(no).localReply().contains("周五"));
        assertEquals("周二",advance(no).fields().get("day").value());
        var follow=plan("那还有什么需要准备？");
        assertFalse(follow.messages().stream().anyMatch(t->t.get("content").contains("周五")));
        assertFalse(String.join("",follow.approved("您现在想要周五。请带上凭证。",true,false)).contains("周五"));
        assertEquals("周日",advance("撤回上次的日期改动。").fields().get("day").value());
        assertEquals("周五",advance("我现在决定换到周五。").fields().get("day").value());
    }

    @Test void eachClauseCanDeclineOrQuestionAFieldWhileAnotherOneChanges() {
        advance("预约周二下午四点，两人，靠窗。");
        var more=advance("请把人数改为五位，换到星期天会不会贵一些？");
        assertEquals("五位",more.fields().get("party").value());
        assertEquals("周二",more.fields().get("day").value());
        var later=advance("别换成靠门，时间改成晚上八点。");
        assertEquals("靠窗",later.fields().get("seat").value());
        assertEquals("晚上八点",later.fields().get("time").value());
        assertTrue(later.history().retired().contains("靠门"));
        var undo=advance("撤销上一次修改。");
        assertEquals("下午四点",undo.fields().get("time").value());
        assertEquals("五位",undo.fields().get("party").value());
    }

    @Test void aTimePeriodNeedsItsOwnClockAndThePreviousClockCanBeRestored() {
        advance("想订位，周四上午七点，五个人。");
        var change=advance("换到晚上。");
        assertTrue(change.pending().contains("time"));
        assertFalse(change.fields().containsKey("time"));
        assertEquals("上午七点",advance("撤回刚才的时间修改。").fields().get("time").value());
        assertEquals("上午九点",advance("改为九点。").fields().get("time").value());
    }

    @Test void noUnrelatedChangesFromInquiriesOrNegatedWithdrawals() {
        advance("我想预约周三中午十二点，三位，靠窗。");
        var snapshot=advance("日期改成周四。");
        for (String q:List.of("怎么取消日期修改？","别撤销刚才日期的改动。","能不能撤回人数调整？")) {
            assertEquals(snapshot.fields(),advance(q).fields(),q);
        }
        var cancel=advance("算了，我不预约了。");
        assertTrue(cancel.withdrawn());
        assertTrue(cancel.fields().isEmpty());
        assertTrue(cancel.history().edits().isEmpty());
    }

    @Test void checkingAnAppliedUndoIsNotRepeatingACancelledTransaction() {
        advance("我想预订星期二下午两点，三位，靠窗。");
        advance("人数改为七位。");
        advance("撤回刚才的人数调整。");
        for (String ask:List.of("帮我复述一下刚才的条件。","我刚才说的要求是什么？","再说一遍我的预约条件。")) {
            var response=plan(ask);
            String heard=String.join("",response.approved("已经帮您改成七位。",true,false));
            for (String fact:List.of("星期二","下午两点","三位","靠窗")) assertTrue(heard.contains(fact),heard);
            assertFalse(heard.contains("已撤回") || heard.contains("七位"),heard);
        }
        for (String status:List.of("刚才办成功了吗？","我现在到底约在哪天？")) {
            String answer=plan(status).localReply();
            assertTrue(answer.contains("核实") || answer.contains("办理结果"),answer);
        }
        assertTrue(plan("按之前的继续办。").localReply().contains("办理结果"));
    }

    @Test void anUnknownConditionBeforeUndoRemainsAvailableToAnAuthorizedAnswer() {
        advance("我准备预约下周一早上九点，五位。");
        advance("人数改成六位。");
        advance("我还需要儿童椅。");
        advance("撤销上次对人数的更改。");
        var response=plan("请复述现在的预约意向。");
        assertTrue(response.localReply().isEmpty());
        assertTrue(response.messages().toString().contains("儿童椅"));
        assertFalse(response.messages().toString().contains("六位"));
        String heard=String.join("",response.approved("您想约下周一早上九点，五位，还需要儿童椅。",true,false));
        assertTrue(heard.contains("五位") && heard.contains("儿童椅"),heard);
    }

    @Test void decliningTheWholeBookingPersistsAcrossPreferenceQuestions() {
        advance("我想预订星期四晚上七点，六位，靠窗。");
        for (String stop:List.of("取消我的预约。","麻烦您把之前的订位取消掉。","请撤销这次预订。",
                "别再替我订餐了。","不用再帮我预约了。")) {
            var removed=d.request(stop).update().next();
            assertTrue(removed.withdrawn() && removed.fields().isEmpty(),stop);
        }
        advance("不用再帮我预约了。");
        for (String ask:List.of("我刚才说的条件有哪些？","再说一遍我的预约偏好。")) {
            var response=plan(ask);
            assertFalse(response.localReply().contains("六位"));
            assertTrue(response.messages().isEmpty());
            var cancelled=advance(ask);
            assertTrue(cancelled.withdrawn());
            assertFalse(cancelled.booking());
            assertTrue(cancelled.fields().isEmpty());
        }
        assertEquals("周六",advance("重新预约周六晚上八点，三位。").fields().get("day").value());
    }

    @Test void decliningToChangeOrAskingAboutCancellationDoesNotDropTheTask() {
        var booking=advance("预订星期四下午两点，六位。");
        for (String text:List.of("不要取消预约。","不用改了，其他先保留。","不用再预约吗？","我想问一下怎么撤销预约。")) {
            var next=d.request(text).update().next();
            assertFalse(next.withdrawn(),text);
            assertEquals(booking.fields(),next.fields(),text);
        }
    }

    @Test void aSupersededValueFromTheSameTurnIsNeitherSpokenNorUndoable() {
        advance("我想预订周二上午十一点，三位。");
        String request="改到星期四，不对，改到周日。";
        var proposed=plan(request);
        var answer=String.join("",proposed.approved("您的预约意向是周四上午十一点，三位。",true,false));
        assertFalse(answer.contains("周四"),answer);
        assertTrue(answer.contains("周日"),answer);
        assertFalse(advance(request).history().retired().isEmpty());
        var next=plan("到店前要准备什么？");
        assertTrue(next.messages().stream().noneMatch(m->m.get("content").contains("星期四")));
        assertEquals("请带好证件。",String.join("",next.approved("您订的是周四。请带好证件。",true,false)));
        var prior=advance("只撤回日期的修改。");
        assertEquals("周二",prior.fields().get("day").value());
        assertEquals("星期四",advance("现在改到星期四。").fields().get("day").value());
        assertFalse(advance("我刚才说的哪天？").history().retired().contains("星期四"));
    }

    @Test void intermediateAmountsAndSeatsStayOutOfHistoryButRangesAreNotCorrections() {
        advance("预约周二下午三点，两个人，靠门。");
        var changed=advance("人数改成六位，更正为八位，座位改成靠窗，换成包间。");
        assertEquals("八位",changed.fields().get("party").value());
        assertEquals("包间",changed.fields().get("seat").value());
        assertTrue(changed.history().retired().containsAll(List.of("六位","靠窗")));
        var next=plan("请再帮我核对。");
        assertFalse(String.join("",next.approved("我理解您要6个人靠窗。",true,false)).contains("靠窗"));
        assertFalse(d.request("周一到周三的费用是多少？").update().next().history().retired().contains("周一"));
    }

    @Test void spokenSelfCorrectionDoesNotNeedASecondChangeVerb() {
        advance("预约明天上午八点，四位。");
        for (String link:List.of("我说错了，是","我刚刚记错了，应该是","口误，","不，","我写错了，")) {
            String text="时间改成九点，"+link+"十一点。";
            String answer=String.join("",plan(text).approved("您的预约意向是九点。",true,false));
            assertFalse(answer.contains("九点"),text);
            assertTrue(answer.contains("十一点"),text);
        }
        assertFalse(d.request("从九点到十一点都可以吗？").update().next().history().retired().contains("九点"));
        assertFalse(d.request("明天九点还是十一点？").update().next().history().retired().contains("九点"));
    }

    @Test void aRetainedTermDoesNotAuthorizeGuessingWhatAnUnknownReplacementMeans() {
        advance("我想预约周三下午三点，四位。");
        String clarify="请再说一下要改哪一项，具体改成什么？";
        for (String line:List.of("人数不变，另一项改成轻松的。","保留原来的时间，其余换成那个。",
                "先不改日期，把那个调整到合适的。")) {
            assertEquals(clarify,plan(line).localReply(),line);
            assertEquals("四位",d.request(line).update().next().fields().get("party").value());
        }
        for (String line:List.of("人数不变，换成靠窗。","日期不变，人数改为五位。",
                "保留时间，我想知道改成其他项目怎么收费？","保留时间，已经改成功了吗？",
                "只撤回刚才的改动，座位不动。","人数先不改。","先不改人数，如果换成别的呢？",
                "逐字复述人数不变，其余换成一个。")) {
            assertNotEquals(clarify,plan(line).localReply(),line);
        }
        advance("数量不变，另一项改成那个。");
        assertEquals("靠门",advance("座位换成靠门。").fields().get("seat").value());
    }

    @Test void aMixedChangeCanReadBackOnlyTheTwoExpresslyStatedFields() {
        advance("预约星期四下午四点，六位，靠门。");
        assertEquals("您想把时间改为上午九点，日期仍是星期四，对吗？",plan("日期不动，把时间改成上午九点。").localReply());
        assertEquals("您想把人数改为三位，座位仍是靠门，对吗？",plan("先不改座位，人数换成三位。").localReply());
        assertTrue(plan("人数照旧，日期改为周日。").localReply().contains("六位"));
        for (String q:List.of("人数照旧，日期改为周日，安排个包间。","人数照旧，日期改成周日一定能订到吗？",
                "不改时间，日期改到周日的话能退款吗？","时间不变，时间改成中午十二点。")) {
            assertFalse(plan(q).localReply().startsWith("您想把"),q);
        }
    }

    @Test void ordinaryQuestionsCannotReplayAnUndoneCondition() {
        advance("我想预约星期三下午两点，六位。");
        advance("改到周五，人数改成九位。");
        advance("只撤销人数的修改。");
        var next=plan("还有哪些准备工作？");
        assertTrue(next.messages().stream().noneMatch(m->m.get("content").contains("九位")));
        assertTrue(next.approved("您希望9个人。",false,false).isEmpty());
        assertEquals("请先查看门店要求。",String.join("",next.approved("您希望9个人。请先查看门店要求。",true,false)));
        String reply=String.join("",next.approved("你打算九个人。",true,false));
        assertFalse(reply.contains("九"));
        assertTrue(reply.contains("六位"));
        assertEquals("十九位要分桌。",String.join("",next.approved("十九位要分桌。",true,false)));
        advance("人数还是九位。");
        assertEquals("您说了九位。",String.join("",plan("我刚才提了什么？").approved("您说了九位。",true,false)));
    }

    @Test void resettingAnIntentNeverConsumesSpeculativeHistory() {
        advance("我想预订星期二晚上七点，六位。");
        var candidate=plan("重新预约周五，三位。");
        assertTrue(candidate.messages().stream().noneMatch(m->m.get("content").contains("六位")));
        assertEquals("六位",advance("如果重新预约周五，手续会变吗？").fields().get("party").value());
        advance("重新预约周五，三位。");
        var next=plan("下一步该怎么做？");
        assertTrue(next.messages().stream().noneMatch(m->m.get("content").contains("星期二")));
        assertEquals("请核对接待要求。",String.join("",next.approved("你希望周二。请核对接待要求。",true,false)));
    }

    @Test void proposalsMustNotTurnWithdrawnSlotsBackIntoDecisions() {
        advance("之前的预约怎么改？");
        var step=plan("改成明天吧，不，先不用改了，只想问怎么操作。");
        assertTrue(step.messages().stream().noneMatch(m->m.get("content").contains("明天")));
        String line=String.join("",step.approved("您要改到明天。请登录原预约平台。",true,false));
        assertEquals("请登录原预约平台。",line);
    }

    @Test void aConsultationKeepsThePlanButNotTheAbandonedProposal() {
        var initial=advance("我想预约周四上午十点，四位。");
        var intent=advance("换成六位，算了，先别变更，先说说改期规则。");
        assertEquals(initial.fields(),intent.fields());
        assertFalse(intent.suspended());
        var after=plan("还有什么要留意吗？");
        assertTrue(after.messages().stream().noneMatch(m->m.get("content").contains("六位")));
        var response=String.join("",after.approved("您提了六个人。证件要求以原预约页面为准。",true,false));
        assertEquals("证件要求以原预约页面为准。",response);
        assertEquals("六位",advance("我要改成六位。").fields().get("party").value());
    }

    @Test void hypotheticalAdviceIsAllowedOnlyWhenActuallyAskedFor() {
        advance("预约周二晚上六点，两位。");
        advance("改成三位。");
        advance("撤回上次修改。");
        var unrelated=plan("还有什么注意事项？");
        assertFalse(String.join("",unrelated.approved("三位。稍等一下。",true,false)).contains("稍等"));
        var hypothesis=plan("假如改回三位，需要再和店家说吗？");
        String answer="如果换成三个人，建议先问问店家。";
        assertEquals(answer,String.join("",hypothesis.approved(answer,true,false)));
        var changed=plan("改成星期天，先不改了，我只问方法。");
        assertEquals("请查看商家说明。",String.join("",changed.approved("如果改到周日，还得交费。请查看商家说明。",true,false)));
    }

    @Test void retractionWithoutBookingNeverInventsABooking() {
        advance("可以调整字体吗？");
        var text=plan("换成黑体，先不换了，我只是问一下怎么改。");
        String decision=String.join("",text.approved("您想换成黑体。",true,false));
        assertFalse(decision.isBlank() || decision.contains("黑体") || decision.contains("预约"));
    }

    @Test void resetClearsUndoHistoryNotOriginalAuthorization() {
        advance("我想订座，周六上午八点，四位。");
        advance("换成九点。");
        var reset=advance("重新预约周二下午三点，两位。");
        assertTrue(reset.history().edits().isEmpty());
        assertEquals(reset.fields(),advance("撤回刚才的时间变更。").fields());
        assertTrue(plan("我刚才改成功了没？").messages().isEmpty());
    }
}
