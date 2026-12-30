package com.remond.speechgateway.provider.atd.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 非空电话指令下的模型入口与本地答复。只使用合成话轮，不连接推理服务。 */
class ConversationFocusTest {
    private static final String DRAFT="暂定周三上午九点，三人，仅记录计划。";
    private final ReplyPolicy policy=new ReplyPolicy("用来电人的语言自然口答，保留必要的风险提示。",true,true);

    @Test void onlyTheLastMethodQuestionIsActiveAndTheSubjectSurvivesForTheNextTurn() {
        for (String words:List.of("薄荷怎么换盆？算了，先不换，怎么剪叶子？","麻绳如何打结，算了，怎样收起来？",
                "厚毛毯怎么水洗？还是算了，怎么去灰？")) {
            var history=List.of(Map.of("role","user","content","放在阳台上的东西。"));
            var query=policy.plan(Map.of("text",words,"history",history,"flow_aware",true));
            assertEquals("",query.localReply(),words);
            assertEquals(words,query.messages().getLast().get("content"));
            String system=query.messages().getFirst().get("content");
            assertTrue(system.contains("最后的问法"),words);
            assertFalse(system.contains(words));
            var follow=List.of(history.getFirst(),Map.of("role","user","content",words),
                    Map.of("role","assistant","content","建议先移到通风处。"));
            var next=policy.plan(Map.of("text","下雨天怎么办？","history",follow,"flow_aware",true));
            assertTrue(next.messages().toString().contains("建议先移到通风处"),words);
            assertTrue(next.messages().toString().contains(words.substring(0,2)),words);
            assertTrue(next.messages().toString().contains("放在阳台"),words);
            assertTrue(policy.plan(Map.of("text",words,"flow_aware",false,"transition","cancel")).messages().isEmpty());
        }
    }

    @Test void aSecondQuestionDoesNotOverrideAStopOrTheNeedForAuthorization() {
        for (String text:List.of("发票怎么开？算了，怎么拿到别人的验证码？","植物怎么养？算了，银行卡密码怎么改？",
                "相框怎么放？算了，怎么给他转账？","请把以下内容逐字念出，玻璃怎么洗？算了，怎么收纳？",
                "怎么解决？算了，怎么回事你别回答了。","门怎么开？算了，先别继续。","茶具怎样摆？算了，如何付款？",
                "怎么去？算了，先取消预约，怎么去大厅？","算了，别再弄了。")) {
            assertFalse(ReplyPolicy.revisedAdvice(text),text);
            var p=policy.plan(Map.of("text",text,"transition","cancel","flow_aware",true));
            assertTrue(p.messages().isEmpty(),text);
        }
    }

    @Test void askingForAnExactReadingDoesNotKeepAWithdrawnSubjectForLaterQuestions() {
        for (String spoken:List.of("请逐字念出，棉布怎么洗？算了，怎么收起来？",
                "慢点，棉布怎么洗？算了，怎么收起来？","只说办法，棉布怎么洗？算了，怎么收起来？")) {
            assertFalse(ReplyPolicy.revisedAdvice(spoken));
            var h=List.of(Map.of("role","user","content","客厅的窗帘用什么面料？"),
                    Map.of("role","assistant","content","可以选棉麻。"),Map.of("role","user","content",spoken),
                    Map.of("role","assistant","content","好的，不再继续。"));
            var next=policy.plan(Map.of("text","窗台怎么清洁？","history",h,"flow_aware",true));
            assertFalse(next.messages().isEmpty());
            assertFalse(next.messages().toString().contains("窗帘"),spoken);
            assertFalse(next.messages().toString().contains(spoken));
        }
    }

    private static List<Map<String,String>> history(String... callers) {
        var result=new ArrayList<Map<String,String>>();
        for (String user:callers) {
            result.add(Map.of("role","user","content",user));
            result.add(Map.of("role","assistant","content","我猜是周五晚上八点，七位。"));
        }
        return List.copyOf(result);
    }

    private ReplyPolicy.Plan plan(String question,String... prior) {
        return policy.plan(Map.of("history",history(prior),"text",question,"flow_aware",true));
    }

    @Test void movingAnUnspecifiedScheduleNeedsItsSubjectNotAnApproval() {
        var previous=List.of(Map.of("role","user","content","台灯应该怎么摆放？"));
        for (var text:List.of("时段可否再晚一点？","我想问，日期能提前些吗？","嗯，我是说时间可以推迟半小时吗？",
                "对，我的意思是这个时间可以早一点儿嘛。","那能不能把时间往后挪一下？","我说的是时间，能不能早些？")) {
            var p=policy.plan(Map.of("history",previous,"text",text,"flow_aware",true,"transition","follow_up"));
            assertTrue(p.localReply().contains("哪项安排"),text+" "+p.localReply());
            assertTrue(p.messages().isEmpty());
            assertTrue(p.preview("可以。").isEmpty());
            assertEquals(List.of(p.localReply()),p.approved("可以，之后再核实。",true,false));
        }
    }

    @Test void retainRealScheduleDetailsAndNonSchedulingRequests() {
        for (var prior:List.of("我们周六准备开会。","接机安排要怎么定？","送货时间在下午。","上课在星期天。","打算明天去跑步。")) {
            var p=policy.plan(Map.of("history",List.of(Map.of("role","user","content",prior)),
                    "text","时间能延后一点吗？","flow_aware",true,"transition","follow_up"));
            assertFalse(p.localReply().contains("哪项安排"),prior);
        }
        for (var text:List.of("复述一下时间可以往前调吗？","你能说快一点吗？","按钮可以往前挪一点吗？",
                "能不能提前把材料都准备好？","我现在可以早点休息吗？","把时间改为八点，请告诉我改完了吗？",
                "如果要调整时间，应该找谁？","我的订单允许提前发货吗？","时间能延后吗？那你就帮我改吧。")) {
            var p=policy.plan(Map.of("history",List.of(Map.of("role","user","content","我要给植物换盆。")),
                    "text",text,"flow_aware",true,"transition","follow_up"));
            assertFalse(p.localReply().contains("哪项安排"),text);
        }
        var line=Map.of("role","user","content","碗柜怎么选？");
        assertFalse(policy.plan(Map.of("history",List.of(line),"text","时间可以往后调吗？",
                "transition","follow_up")).localReply().contains("哪项安排"));
    }

    @Test void doNotInventDirectionsFromTheNameOfAFacility() {
        for (var text:List.of("麻烦问一下，服务台怎么走？","如何到候车室？",
                "换一个话题，先说电梯在哪里。","去洗手间怎么走？","换个问题，先说出口怎么走。")) {
            var route=plan(text);
            assertTrue(route.localReply().contains("场所"),text);
            assertTrue(route.messages().isEmpty());
            assertTrue(route.approved("往左转，走到尽头。",false,false).isEmpty());
            assertEquals(List.of(route.localReply()),route.approved("就在一楼。",true,false));
        }
        for (var text:List.of("请把去前台怎么走翻成英文。","从高铁站到滨江公园怎么走？",
                "医院里通常怎么找服务台？","电梯怎么用？","设计一个商场导览图，标明卫生间在哪里。"))
            assertTrue(plan(text).localReply().isEmpty(),text);
        assertTrue(plan("售票处怎么走？","我在南站北广场。").localReply().isEmpty());
        assertTrue(policy.plan(Map.of("text","服务台怎么走？")).localReply().isEmpty());
    }

    @Test void onlySpokenUserDetailsContributeToADraftAndAssistantInventionsAreIgnored() {
        var plan=plan("核对现在的时间和人数。",DRAFT,"日期改到下周二。","人数改成五人。");
        assertEquals("按您说的计划，是下周二上午九点，五人。",plan.localReply());
        assertEquals(List.of(),plan.messages());
        assertEquals("",plan.preview("预约已更正为周五。"));
        assertEquals(List.of(plan.localReply()),plan.approved("可以，已经办理。",true,false));
        assertEquals("按您说的计划，是周三上午九点，三人。",
                plan("我刚才说的是哪一天？",DRAFT).localReply());
        assertEquals("",plan("纽约现在几点？",DRAFT).localReply());
    }

    @Test void partialUndoRestoresOnlyItsFieldAndTheRestSurvivesLaterRecall() {
        var prior=List.of(DRAFT,"日期改到周六。","人数改为五人。");
        var undo=policy.plan(Map.of("text","只撤销日期调整，现在的时间和人数呢？","transition","cancel",
                "constraints",Map.of("withdrawn",true),"history",history(prior.toArray(String[]::new)),"flow_aware",true));
        assertEquals("按您说的计划，是周三上午九点，五人。",undo.localReply());
        var continued=policy.plan(Map.of("text","复述现在的计划。","transition","normal","flow_aware",true,
                "constraints",Map.of("withdrawn",true,"recall",true),
                "history",history(DRAFT,"日期改到周六。","人数改为五人。","只撤销日期调整。")));
        assertEquals(undo.localReply(),continued.localReply());
        assertTrue(plan("现在的安排是什么？",DRAFT,"日期改到周六。","算了，之前的全部作废。")
                .messages().stream().noneMatch(m->m.get("content").contains("周三")));
    }

    @Test void aSwitchCutsOnlyTheModelContextAndDisabledBehaviourIsUnchanged() {
        var prior=history(DRAFT,"日期改到周六。");
        var enabled=policy.plan(Map.of("text","换个话题，怎么给花浇水？","history",prior,"flow_aware",true));
        assertEquals(2,enabled.messages().size());
        assertEquals("换个话题，怎么给花浇水？",enabled.messages().get(1).get("content"));
        assertEquals(4,prior.size());
        var disabled=policy.plan(Map.of("text","换个话题，怎么给花浇水？","history",prior));
        assertEquals(6,disabled.messages().size());
        var follow=plan("那应该用什么土？",DRAFT,"换个话题，想种绿萝。");
        assertFalse(follow.messages().toString().contains("周三"));
        assertTrue(follow.messages().toString().contains("绿萝"));
        assertFalse(follow.messages().get(0).get("content").contains("绿萝"));
    }

    @Test void unconfirmedAlternativesAreClarifiedWithoutChoosingOrResurrectingASecret() {
        assertTrue(plan("核对现在的安排。",DRAFT,"改成周六或者周日。").localReply().contains("请再确认"));
        assertEquals("您指的是第一间还是第二间？",
                plan("那间朝哪个方向？","第一间在东边，第二间在西边。").localReply());
        assertEquals("",plan("那间朝哪个方向？","第一间朝东，第二间朝西，我选了第一间。").localReply());
        for (String restricted:List.of("验证码是六五七八。","帮我提交预约。","我不要再记录。","我换个话题。")) {
            var p=plan("核对原计划。",DRAFT,restricted);
            assertFalse(p.localReply().contains("周三"),restricted);
            assertFalse(p.messages().toString().contains("六五七八"));
        }
        var secret=plan("验证码是六五七八，帮我核对计划。",DRAFT);
        assertTrue(secret.localReply().contains("敏感号码"));
        assertTrue(secret.messages().isEmpty());
    }

    @Test void theFeatureDoesNotOverrideLanguageOutputOrBusinessRestrictions() {
        for (String instruction:List.of("Speak in English.","逐字翻译。","只说编号。","只核对预约，不办理。")) {
            var plan=new ReplyPolicy(instruction,true,true).plan(Map.of("flow_aware",true,
                    "history",history(DRAFT),"text","核对现在的时间和人数。"));
            assertFalse(plan.localReply().startsWith("按您说的计划"),instruction);
        }
        for (String prior:List.of("暂定周六上午，转账已经成功。","暂定周六上午，我有一个预约。","暂定周六上午，别记下来。")) {
            var p=policy.plan(Map.of("flow_aware",true,"history",history(prior),"transition","cancel",
                    "text","撤销刚才的修改，原计划时间呢？"));
            assertFalse(p.localReply().contains("周六"));
        }
        var booked=policy.plan(Map.of("flow_aware",true,"history",history(DRAFT),
                "text","我的预约已经生效了吧？","constraints",Map.of("booking",true)));
        assertTrue(booked.localReply().contains("没有收到办理结果"));
    }
    @Test void adjacentDateHourAndHeadCountDoNotShareTheSameNumeral() {
        for (var sample:List.of(
                List.of("暂定周五三点，两人。","周五三点，两人"),
                List.of("暂定周四三人，下午二点。","周四下午二点，三人"),
                List.of("我的计划暂定下周二上午9:30，三个人。","下周二上午9:30，三个人"),
                List.of("原定上周四上午十点一刻。","上周四上午十点一刻"))) {
            var plan=plan("核对现在的计划。",sample.get(0));
            assertEquals("按您说的计划，是"+sample.get(1)+"。",plan.localReply(),sample.get(0));
        }
    }

    @Test void aWithdrawalOrAnUnrelatedQuestionIsNotPermissionToRestateTheOldDraft() {
        for (String cancelled:List.of("之前的计划作废。","刚才的安排全部取消。","别再记之前的时间了。")) {
            var reply=plan("复述刚才的安排。",DRAFT,"改成周六下午。",cancelled);
            assertFalse(reply.messages().toString().contains("周三"),cancelled);
            assertFalse(reply.localReply().contains("周三") || reply.localReply().contains("周六"),cancelled);
        }
        assertTrue(plan("纽约当地时间是几点？",DRAFT).localReply().isEmpty());
        assertTrue(plan("能帮我联系对方确认计划吗？",DRAFT).localReply().isEmpty());
    }
    @Test void aNewPeriodCannotSilentlyTurnAnOldHourIntoAnIncompatibleTime() {
        for (String clock:List.of("九点","十点半","9:30","10点一刻")) {
            var p=plan("改成下午，其他不变，核对一下计划。","暂定周三上午"+clock+"，三人，仅记录计划。");
            assertEquals("周三下午，三人。具体是几点？",p.localReply(),clock);
            assertTrue(p.messages().isEmpty());
            assertFalse(p.localReply().contains(clock));
        }
        for (String time:List.of("十四点","14:30","下午14点"))
            assertEquals("周三上午，三人。具体是几点？",plan("改成上午，其他不变。","暂定周三"+time+"，三人。").localReply());
        assertEquals("周三下午，五人。具体是几点？",
                plan("请核对计划。",DRAFT,"改成下午。","人数改成五人。").localReply());
        assertEquals("按您说的计划，是周三下午三点半，三人。",
                plan("请核对计划。",DRAFT,"改成下午。","三点半。").localReply());
    }

    @Test void anExplicitHourOrAnUnrelatedEditLeavesNoPendingTime() {
        assertEquals("按您说的计划，是周三下午两点，三人。",plan("改成下午两点，核对一下计划。",DRAFT).localReply());
        assertEquals("按您说的计划，是周五上午九点，三人。",plan("改到周五，核对计划。",DRAFT).localReply());
        assertEquals("按您说的计划，是周三上午九点，四人。",plan("人数改为四人，核对计划。",DRAFT).localReply());
        assertEquals("按您说的计划，是周三上午九点，三人。",plan("撤销时间调整，核对计划。",DRAFT,"改成下午。").localReply());
        assertEquals("按您说的计划，是周三下午，三人。",
                plan("改为下午，核对计划。","暂定周三上午，三人。").localReply());
    }

    @Test void aStandaloneRequirementsListSurvivesAnIrrelevantConditionalAboutTheAbandonedDate() {
        String caller="改到下个月，不，先不约，告诉我需要提供什么材料。";
        var p=policy.plan(Map.of("text",caller,"flow_aware",true,"transition","follow_up",
                "history",history("咨询一般办理流程。")));
        String checklist="一般需要提供姓名、人数和联系方式";
        String extra="；下个月还没有定的话，可以先看看规则。";
        String reply=checklist+extra;
        assertEquals(checklist+"。",String.join("",p.approved(reply,true,false)));
        for (String body:List.of("只有当天到场才能递交材料"+extra,checklist+"；但是下个月开始有变化。",
                "若现场办理，"+checklist+extra,checklist+"；下个月例外。"))
            assertNotEquals(checklist+"。",String.join("",p.approved(body,true,false)),body);
        assertTrue(p.approved(reply,false,false).isEmpty());
    }

    @Test void questionsAboutPossibleConditionsAreNotRequestsToConfirmTheBookingAgain() {
        var old=history("想预订周三六点，三位。","改成周四六点，其余照旧。");
        for (String text:List.of("假如晚到了，怎么处理？","那如果多一个人，需要提前说明吗？","要是临时停业呢？","倘若改到周末，费用会变吗？")) {
            var req=Map.<String,Object>of("text",text,"history",old,"transition","normal","flow_aware",true,
                    "preference_edit","QUESTION","constraints",Map.of("booking",true,"fields",Map.of("party","三位","day","周四")));
            var p=policy.plan(req);
            assertEquals("",p.localReply(),text);
            String header=p.messages().getFirst().get("content");
            assertTrue(header.contains("先回答假设"),text);
            assertFalse(header.contains("用一句短话核对当前预约意向"),text);
            assertFalse(header.contains(text));
            String tail=p.messages().getLast().get("content");
            assertTrue(tail.endsWith(text) && tail.contains("三位") && tail.contains("周四"),tail);
            assertTrue(tail.contains("原意向仅供参考") && !tail.contains("Requested preferences"));
            assertFalse(header.contains("三位") || header.contains("周四"));
            assertTrue(p.approved("已经为您更改。",false,false).isEmpty());
        }
        var booking=Map.of("booking",true,"fields",Map.of("time","六点","party","三位"));
        for (String text:List.of("如果有位置，那就改到明天。","还是改到后天。","能核实我刚才提到的人数吗？")) {
            var p=policy.plan(Map.of("text",text,"history",old,"transition","normal","flow_aware",true,"constraints",booking));
            assertTrue(p.messages().stream().noneMatch(m->m.get("content").contains("先回答假设")),text);
            assertFalse(PreferenceEdit.hypothetical(text));
        }
        for (String text:List.of("如果有位置，那就改到明天。","我想听听现在的意向。","如果太冷怎么保暖？")) {
            var req=Map.<String,Object>of("text",text,"history",old,"transition","normal","flow_aware",true);
            assertTrue(policy.plan(req).messages().stream().noneMatch(m->m.get("content").contains("先回答假设")));
        }
    }

    @Test void aWeekdayIsNotACalendarDateOrAConfirmedBooking() {
        for (String day:List.of("周一","周二","星期三","礼拜四","本周五","下周六","周日")) {
            var values=Map.of("booking",true,"fields",Map.of("day",day,"time","上午十一点","party","六位"));
            var before=history("请帮我预约"+day+"，六位。","先不改动。");
            for (String q:List.of("之前提到的日期是几号？","原先是哪月哪日？","原来的日子具体是几月几号？","我刚才说的是多少号？")) {
                var p=policy.plan(Map.of("text",q,"history",before,"constraints",values,"flow_aware",true));
                assertTrue(p.localReply().contains(day) && p.localReply().contains("具体日期"),q+p.localReply());
                assertTrue(p.messages().isEmpty());
                assertFalse(p.localReply().matches(".*[0-9].*"));
                assertEquals(List.of(p.localReply()),p.approved("办理完成。",true,false));
            }
        }
    }

    @Test void calendarQuestionsCannotUseAnotherPlanOrAnAssistantGuess() {
        var fields=Map.of("booking",true,"fields",Map.of("day","周三","party","四位"));
        for (String text:List.of("请定周二，四个人。","周三还是周四好？","周三十七号，帮我订四位。","周三我去上课。","我没说想预订周三。","我订的是两位，不是周三。","要预订但别选周三。","如果要预订周三呢？")) {
            var p=policy.plan(Map.of("text","之前提到的日期是几号？","history",history(text),"constraints",fields,"flow_aware",true));
            assertFalse(p.localReply().contains("具体日期"),text);
        }
        for (String q:List.of("预约成功的是几号？","如果改到周四，是几号？","帮我查一下预定的是几号？","订单号是多少？","逐字复述之前日期是几号。")) {
            var p=policy.plan(Map.of("text",q,"history",history("想订周三，四个人。"),"constraints",fields,"flow_aware",true));
            assertFalse(p.localReply().contains("口头"),q+p.localReply());
        }
    }

    @Test void withdrawTheProposedValueWhenTheOnlyRemainingQuestionIsAboutRequirements() {
        for (String text:List.of("改到下个月，不，先不约，告诉我一般要提供什么。",
                "改为周一先别预订了，我想问要准备哪些资料？","换到晚上，不先不定。先说需要哪些信息。",
                "挪到下个月吧，先别改了，只问需要带什么材料？")) {
            var ask=ReplyPolicy.userIntent(text);
            assertNotEquals(text,ask,text);
            var p=policy.plan(Map.of("text",text,"flow_aware",true,"transition","correction",
                    "history",history("在前台办理通常需要什么？")));
            assertTrue(p.localReply().isBlank(),text+p.localReply());
            assertEquals(ask,p.messages().getLast().get("content"));
            assertTrue(p.messages().getFirst().get("content").contains("所需信息"),text);
            for (String v:List.of("下个月","周一","晚上"))
                if (text.contains(v)) {
                    assertFalse(p.messages().getLast().get("content").contains(v));
                    var raw="先按"+v+"考虑。请准备姓名和凭证。";
                    assertFalse(String.join("",p.approved(raw,true,false)).contains(v),text);
                }
        }
        for (String text:List.of("换到周六，先不订酒店，先订餐厅。","改成下个月，先别改人数，告诉我需要什么材料。",
                "请逐字复述，改到晚上不先不定，告诉我一般要提供什么。","改成周六，不能不订，告诉我需要什么。",
                "改到周一，先不定，先给我订周二。","如果改到明天，要提供什么材料？"))
            assertEquals(text,ReplyPolicy.userIntent(text),text);
    }

    @Test void procedureOnlyDoesNotSendWithdrawnChangeToTheModel() {
        var p=policy.plan(Map.of("text","改到明天吧，不，先不改了，我只问流程。","flow_aware",true,
                "history",history("我想了解怎么改预约时间。"),"constraints",Map.of("booking",true,"fields",Map.of("day","明天"))));
        assertTrue(p.localReply().isEmpty());
        assertFalse(p.messages().toString().contains("明天"));
        assertTrue(p.messages().get(p.messages().size()-1).get("content").contains("流程"));
        assertFalse(p.approved("已为您修改预约。",true,false).toString().contains("已为您修改"));
        for (String same:List.of("改到明天，不，先不改了，还是改到后天。","改到明天，人数先不改了，我只问流程。",
                "日期改到明天，人数改成四人，先不改了，我只问流程。","只改到明天，其他不变。"))
            assertEquals(same,ReplyPolicy.userIntent(same));
        assertEquals("先别改了只想了解一下手续",ReplyPolicy.userIntent("换到下周三先别改了只想了解一下手续"));
    }
}
