package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReversalClaimTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用普通话回答。",true);
    private final ReplyPolicy.Plan advice=policy.plan(Map.of("flow_aware",true,"transition","follow_up",
            "text","调整到周日下午，先不换了，只想咨询一下手续。",
            "history",List.of(Map.of("role","user","content","想问一下换课的手续。"))));

    @Test void droppingARequestedChangeDoesNotMeanTheServiceRolledItBack() {
        assertTrue(advice.localReply().isEmpty());
        assertFalse(advice.messages().toString().contains("周日"));
        assertFalse(advice.messages().getFirst().get("content").contains("已经撤回"));
        assertTrue(advice.messages().getFirst().get("content").contains("流程"));
        String steps="先查看课程详情里的可选时间，再带上报名凭证向老师核实所需材料。";
        for(String lead:List.of("您的申请已经撤回。","变更申请撤回成功，","已撤回改动，仅介绍操作步骤。","系统已将预约撤回。")) {
            String raw=lead+steps;
            assertTrue(advice.approved(raw,false,false).isEmpty());
            assertTrue(advice.preview(raw).isEmpty());
            assertTrue(advice.approved(raw,true,true).isEmpty());
            assertEquals(steps,String.join("",advice.approved(raw,true,false)));
            assertEquals(List.of(Safety.noConfirmation(true)),advice.approved(steps+lead,true,false));
        }
    }

    @Test void droppingAResultMustNotApproveAnUnverifiedRemainder() {
        for(String text:List.of("我已帮您撤回订单。","申请已经撤回，不用再重新申请。","已为您撤回申请，原订单恢复了。",
                "您的申请撤回成功。请再查看一下，我已经提交退款。")) {
            assertEquals(List.of(Safety.noConfirmation(true)),advice.approved(text,true,false));
        }
        var other=policy.plan(Map.of("text","能给几个学习建议吗？"));
        String raw="我已经帮您撤回申请。";
        assertTrue(other.preview(raw).isEmpty());
        assertFalse(String.join("",other.approved(raw,true,false)).contains("撤回"));
    }

    @Test void ordinaryExplanationsAndInstructionsRemainUnchanged() {
        for(String text:List.of("如果申请已撤回，先向老师确认能否重新提交。","请查看申请是否已撤回，再联系老师。",
                "申请撤回成功后，可回到主页查看状态。","我无法确认订单已撤回。","如何找回已撤回的消息？")) {
            assertEquals(text,String.join("",advice.approved(text,true,false)));
        }
    }
}
