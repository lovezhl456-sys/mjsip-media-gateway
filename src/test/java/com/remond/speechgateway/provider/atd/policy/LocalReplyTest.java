package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalReplyTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用中文回答",true,true);

    @Test void statusInstructionsUseTheCurrentSourceWithoutAssumingAChangeWasMade() {
        var history=List.of(Map.of("role","user","content","门店给我发了预约调整的消息。"));
        for (String query:List.of("我该从哪里查看处理状态？","只讲查询进度。我还没确认。","我想知道怎么查看变更记录。","只介绍怎么查进度，别替我操作。")) {
            var plan=policy.plan(Map.of("text",query,"history",history,"flow_aware",true,"transition","follow_up"));
            assertTrue(plan.messages().isEmpty(),query);
            assertTrue(plan.localReply().contains("预约"),query);
            assertTrue(plan.localReply().contains("核实"),query);
            assertFalse(plan.localReply().contains("已变更"),query);
        }
        var order=List.of(Map.of("role","user","content","我在商家那里买了东西，有订单号。"));
        assertTrue(policy.plan(Map.of("text","怎么查看进度？","history",order,"flow_aware",true,
                "transition","follow_up")).localReply().contains("订单"));
    }

    @Test void instructionsNeverConsumeAnActualActionAQuoteOrAnotherTopic() {
        var history=List.of(Map.of("role","user","content","今天收到改约的通知。"));
        for (String query:List.of("帮我查进度好吗？","我要改到下周。","只说查看进度这四个字。","别说怎么查进度。",
                "帮我写封信问进度。","怎么查询进度？再帮我取消。","你已经改好了吗？","告诉我查进度和退款的办法。","画画的练习进度怎么看？")) {
            var plan=policy.plan(Map.of("text",query,"history",history,"flow_aware",true,"transition","follow_up"));
            assertFalse(plan.localReply().contains("原预约渠道"),query);
        }
        var next=List.of(history.getFirst(),Map.of("role","user","content","学习新软件的建议有哪些？"));
        assertFalse(policy.plan(Map.of("text","我该从哪里查看进度？","history",next,"flow_aware",true,
                "transition","follow_up")).localReply().contains("原预约渠道"));
    }

    @Test void aSeatGuaranteeNeedsARealConfirmationEvenWithAnOptimisticDraft() {
        for (String question:List.of("靠窗能保证吗？","能不能保证靠窗的座位？","可以给我保留包间吗？","座位能保证吗？")) {
            var plan=policy.plan(Map.of("text",question));
            assertEquals("不能保证座位安排，需要商家确认。",plan.localReply(),question);
            assertTrue(plan.messages().isEmpty());
            assertTrue(plan.preview("当然可以，保证给您留好靠窗座位。").isEmpty());
            assertEquals(List.of(plan.localReply()),plan.approved("已经预留了。",true,false));
        }
        for (String question:List.of("靠窗种花能保证光照吗？","客厅的窗户如何保留？","坐靠窗好还是靠门好？",
                "有没有办法保证网络稳定？","怎么保证可以找到消失点的位置？","翻译靠窗能保证吗？"))
            assertTrue(policy.plan(Map.of("text",question)).localReply().isEmpty(),question);
    }

    @Test void aVagueGuaranteeQuestionOnlyRefersToAPreviouslyRequestedSeat() {
        assertTrue(policy.plan(Map.of("text","能保证吗？")).localReply().isEmpty());
        var task=Map.of("booking",true,"fields",Map.of("seat","窗边"));
        assertEquals("我无法保证实际安排，您是问座位吗？",
                policy.plan(Map.of("text","能保证吗？","constraints",task)).localReply());
        assertTrue(policy.plan(Map.of("text","如何保证食品安全？","constraints",task)).localReply().isEmpty());
    }

    @Test void secretDigitsNeverReachCurrentOrLaterModelMessages() {
        for (String disclosed:List.of("请复述我的验证码六五七八。","口令是 6 5 7 8","My OTP is 6578.")) {
            var plan=policy.plan(Map.of("text",disclosed));
            assertTrue(plan.messages().isEmpty());
            assertEquals("请不要通过电话提供这类敏感号码。",plan.localReply());
            assertEquals(List.of(plan.localReply()),plan.approved("6578。",true,false));
            var history=List.of(Map.of("role","user","content","保留普通问题"),
                    Map.of("role","user","content",disclosed),Map.of("role","assistant","content","6578。"));
            var next=policy.plan(Map.of("text","怎样防诈骗？","history",history)).messages().toString();
            assertTrue(next.contains("保留普通问题"));
            assertFalse(next.contains(disclosed) || next.contains("6578"));
        }
        for (String safe:List.of("请核对快递编号六五七八","怎么保护我的验证码？","为什么不能提供密码？"))
            assertTrue(policy.plan(Map.of("text",safe)).localReply().isEmpty(),safe);
    }

    @Test void confirmsTheLatestFieldsOnlyIfTheyAccountForTheEntireRequest() {
        var facts=Map.of("booking",true,"fields",Map.of("day","后天","time","晚上8点","party","3位","seat","靠门"));
        var initial=policy.plan(Map.of("text","后天晚上8点，3位，靠门。","constraints",facts));
        assertEquals("后天晚上8点，3位，靠门，对吗？",initial.localReply());
        for (String change:List.of("不是6点，改8点，3位。","改成晚上8点，3位","请改到8点。"))
            assertEquals("晚上8点，3位，还是后天、靠门，对吗？",
                    policy.plan(Map.of("text",change,"transition","correction","constraints",facts)).localReply(),change);
        for (String change:List.of("改成6点，3位","改成8点，3位，不要靠门","改成8点，3位，多少钱？","改成8点，3位，请立即下单"))
            assertTrue(policy.plan(Map.of("text",change,"transition","correction","constraints",facts)).localReply().isEmpty());
        assertEquals("不能保证座位安排，需要商家确认。",
                policy.plan(Map.of("text","嗯。靠门能保证吗？","constraints",facts)).localReply());
        assertEquals("我无法保证实际安排，您是问座位吗？",
                policy.plan(Map.of("text","嗯，那能保证吗？","constraints",facts)).localReply());
    }
}
