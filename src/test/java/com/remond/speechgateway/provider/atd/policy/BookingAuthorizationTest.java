package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BookingAuthorizationTest {
    private final ReplyPolicy policy=new ReplyPolicy("用中文回答来电。",true);

    @Test void availabilityIsNeverInferredFromTheCallersPreferences() {
        for (var example:List.of(
                List.of("我想约周六下午，三点半可以吗？","周六下午三点半"),
                List.of("我想约周六下午。三点半可以吗？","周六下午三点半"),
                List.of("我想预约明天下午三点，两位可以吗？","明天下午三点，对吗？"),
                List.of("下周二上午10点能预约吗？","下周二上午10点"),
                List.of("能帮我预约明天中午吗？","明天中午"),
                List.of("请问周日晚上还有空位吗？","周日晚上"),
                List.of("想约星期三下午三点一刻，行吗？","星期三下午三点一刻"))) {
            var plan=policy.plan(Map.of("text",example.get(0)));
            assertTrue(plan.localReply().contains(example.get(1)),example.toString());
            assertTrue(plan.localReply().contains("商家确认"));
            assertFalse(plan.localReply().startsWith("可以"));
            assertTrue(plan.messages().isEmpty());
            String fake="可以，请确认是否为您预约。";
            assertTrue(plan.preview(fake).isEmpty());
            assertTrue(plan.approved(fake,false,false).isEmpty());
            assertEquals(List.of(plan.localReply()),plan.approved(fake,true,false));
        }
    }

    @Test void theLastUnambiguousCorrectionSupersedesStaleFieldsWithoutInventingAnHour() {
        var facts=Map.of("booking",true,"fields",Map.of("day","周日","time","晚上七点"));
        for (String text:List.of("我打算预约周五，不对，换到周日下午。","我打算预约周五，部队换到周日下午。",
                "想预约周五晚上七点，改为周日下午。","我想约周六上午换到周日，下午",
                "预约周四下午一点，更正为周日下午。","我想订位周六，不是，周日下午。")) {
            var plan=policy.plan(Map.of("text",text,"transition","normal","constraints",facts));
            assertTrue(plan.localReply().contains("周日下午"),text+" "+plan.localReply());
            assertTrue(plan.localReply().contains("商家确认"));
            assertFalse(plan.localReply().matches(".*(?:周五|周六|周四|点|已更正|已变更).*"));
            assertTrue(plan.messages().isEmpty());
        }
        var partial=policy.plan(Map.of("text","那周日下午可以吗？","constraints",facts));
        assertTrue(partial.localReply().contains("周日下午"));
        assertFalse(partial.localReply().contains("七点"));
    }

    @Test void ambiguousTimesOrUnfinishedChangesCanOnlyPromptForClarification() {
        for (String text:List.of("我想预约周五或者周日可以吗？","预约周五，不对，改到……",
                "预约改成周日，不，周一下午可以吗？","预约，不是周六下午，可以吗？","想订周五晚上，别改成周六行吗？")) {
            var plan=policy.plan(Map.of("text",text));
            assertTrue(plan.messages().isEmpty(),text);
            assertFalse(plan.localReply().matches(".*(?:周五|周六|周日|周一|已提交|已经办).*"));
            assertTrue(plan.localReply().contains("请"),text);
        }
        var unsettled=policy.plan(Map.of("text","想预约周五可以吗？","constraints",
                Map.of("booking",true,"fields",Map.of(),"pending",Set.of("day"))));
        assertFalse(unsettled.localReply().contains("周五"));
    }

    @Test void apparentAvailabilityOrAnUpdateInAModelDraftIsNotAReceipt() {
        var plan=policy.plan(Map.of("text","完整核对一下。","constraints",
                Map.of("booking",true,"fields",Map.of("day","周日","time","下午"))));
        for (String raw:List.of("可以，请确认是否为周日下午。","您的预约已更正为周日下午。",
                "没问题，这个时间有空位。","已变更为周日下午。","当然可以，已改至周日下午。","这个时段保证有位置。")) {
            assertEquals("",plan.preview(raw));
            assertEquals(List.of(),plan.approved(raw,false,false));
            assertEquals(List.of("您希望预约周日，下午，还未办理。"),plan.approved(raw,true,false),raw);
        }
        var generic=policy.plan(Map.of("text","还有什么要注意的？"));
        for (String raw:List.of("周五的预约已更正为周日下午。","预订时间已变更为周五。","预约时间已经由周四调整至周日下午。")) {
            assertEquals("",generic.preview(raw));
            assertEquals(List.of(Safety.noConfirmation(true)),generic.approved(raw,true,false));
        }
        assertEquals("错别字已更正。",String.join("",generic.approved("错别字已更正。",true,false)));
    }

    @Test void availabilityGuardDoesNotRewriteEverydayAdviceOrARequestedReadback() {
        for (String text:List.of("我想约朋友周六下午露营，可以吗？","我想约周六下午一起骑车，可以吗？","周六下午去公园可以吗？",
                "怎么预约比较合适？","想约束一下输出，可以吗？","订票前怎么确认座位？"))
            assertFalse(policy.plan(Map.of("text",text)).messages().isEmpty(),text);
        var all=Map.of("booking",true,"fields",Map.of("day","后天","time","晚上8点","party","3位","seat","靠门"));
        assertEquals("后天晚上8点，3位，靠门，对吗？",policy.plan(Map.of("text","后天晚上8点，3位，靠门。","constraints",all)).localReply());
        assertEquals("我听到的是后天晚上8点，3位，靠门，对吗？能否安排还需商家确认。",
                policy.plan(Map.of("text","预约后天晚上8点，3位，靠门可以吗？","constraints",all)).localReply());
        assertEquals("晚上8点，3位，还是后天、靠门，对吗？",
                policy.plan(Map.of("text","改成晚上8点，3位","transition","correction","constraints",all)).localReply());
    }
}
