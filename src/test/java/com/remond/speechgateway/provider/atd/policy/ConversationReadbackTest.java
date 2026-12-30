package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConversationReadbackTest {
    private ReplyPolicy.Plan plan(String prior,String ask,String transition){
        return new ReplyPolicy("",true,true).plan(Map.of("history",List.of(
                Map.of("role","user","content",prior),
                Map.of("role","assistant","content","我在听。")),
                "text",ask,"transition",transition,"flow_aware",true));
    }

    @Test void privacyActionAndDoNotRememberAreNotReopened() {
        for(String prior:List.of("原来周六上午，改成周日下午，订单已付款。",
                "原来周六上午，改成周日下午，验证码不要忘记。","原来周六上午，改成周日下午，不要再记录。")){
            var p=plan(prior,"取消刚才的调整，时间是什么？","cancel");
            assertTrue(p.messages().isEmpty());
            assertFalse(p.localReply().contains("周六"),prior);
        }
        var body=plan("暂定下周五上午两个人，仅记录，不要办理。","操作已经成功了吗？","normal");
        assertFalse(body.localReply().contains("周五"));
        assertTrue(body.messages().stream().noneMatch(e->e.get("content").contains("下周五")));
    }

    @Test void noExecutionOrNewExternalRequestWhileRestatingAPersonalPlan() {
        var p=plan("原来周六上午十点，改成周日下午一点。","撤销刚才的修改，原计划时间呢？","cancel");
        assertEquals("按您说的计划，是周六上午十点。",p.localReply());
        assertTrue(p.messages().isEmpty());
        var q=plan("暂定后天上午四人，只记录，暂时不要办理。","改成下午，其余不变，新的时间和人数呢？","correction");
        assertEquals("按您说的计划，是后天下午，四人。",q.localReply());
        assertTrue(q.messages().isEmpty());
    }

    @Test void noGuessWhenBothHaveSameMeasureAndNeitherWasSelected() {
        var q=plan("第一间房在东边，第二间房在西边。","那间房朝哪个方向？","normal");
        assertEquals("您指的是第一间还是第二间？",q.localReply());
        assertTrue(q.messages().isEmpty());
        assertTrue(plan("第一间房在东边，第二间房在西边。","我问的是第二间。","normal").localReply().isEmpty());
    }
}
