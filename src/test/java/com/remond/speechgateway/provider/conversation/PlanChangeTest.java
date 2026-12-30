package com.remond.speechgateway.provider.conversation;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PlanChangeTest {
    @Test void oneTimeChangeAndAnExplicitUndoSelectTheRightFields() {
        String prior="原来是周日上午十点，挪到周三下午一点。";
        assertEquals("周日上午十点",PlanChange.recall(prior,"收回刚才的调整，确认下日期时间？"));
        assertEquals("",PlanChange.recall(prior,"不要取消，确认一下时间？"));
        assertEquals("",PlanChange.recall("我原来预约周五，改到周六。","撤回调整，日期呢？"));
        assertEquals("",PlanChange.recall("原来周五下午，换到周六，改到周日。","撤回调整，时间呢？"));
    }
    @Test void aQuestionAboutADraftDoesNotModifyTheDraft() {
        String prior="暂定明天晚上练习，一共四位。只做记录。";
        assertEquals("明天晚上，四位",PlanChange.recall(prior,"要是改成上午，原来的人数和时间呢？"));
        assertEquals("明天上午，四位",PlanChange.recall(prior,"改为上午，其他都不变，帮我核对计划。"));
        assertEquals("",PlanChange.recall(prior,"改为上午，另外再多一人，其他不变，时间和人数呢？"));
        assertEquals("",PlanChange.recall(prior,"明天提前到上午，其他不变，需要办理成功的时间。"));
    }
    @Test void reassessAmbiguousSelectionAndRelativeOrder() {
        var earlier=List.of("清单共三项。");
        assertTrue(PlanChange.position(earlier,"删除第一项，第一项是哪种？").contains("第二项"));
        assertTrue(PlanChange.position(earlier,"最后一个移走以后，最后一个是什么？").contains("倒数第二"));
        assertTrue(PlanChange.position(earlier,"别把首项删除，先保留第一条。").isEmpty());
        assertEquals("您指的是第一班还是第二班？",SpokenFocus.clarification("第一班在早上，第二班在晚上。","那班车几点发车？"));
        assertEquals("",SpokenFocus.clarification("第一班在早上，第二班在晚上，我选第一班。","那班车几点发车？"));
        assertEquals("",SpokenFocus.clarification("第一件是红色的，第二件是白色的。","那件红色的叫什么？"));
        assertTrue(SpokenFocus.hint(List.of("两件货物。"),"","第一件改为绿色，第二件保持不变。")
                .indexOf("当前明确提及第二件")<0);
    }
}
