package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SpokenQuantityTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用普通话回答。",false);

    @Test void brokenQuantityDoesNotBecomeAnInventedTotalOrAnEarlyAnswer() {
        for (String q:List.of("这批书总共有三十，六本，怎么打包？","我买了40，5个袋子，该怎么放？",
                "这张桌子宽一百，三十厘米，需要多大桌布？","布料长两米，五，应该怎么剪？")) {
            var plan=policy.plan(Map.of("text",q));
            assertTrue(plan.localReply().contains("没听清"),q);
            assertTrue(plan.messages().isEmpty());
            assertEquals("",plan.preview("没问题，我来安排。"));
            assertTrue(plan.approved("没问题。",false,false).isEmpty());
            assertEquals(List.of(plan.localReply()),plan.approved("建议直接购买。",true,false));
        }
    }

    @Test void aDigitOnlyInTheShortReadingRequiresConfirmationWithoutChangingTheWords() {
        String q="测得高度为三米，最应该买多长？";
        assertTrue(ReplyPolicy.needsMeasurementCheck(q));
        assertTrue(ReplyPolicy.measurementConflict(q,"4，应该买多长。"));
        assertTrue(ReplyPolicy.measurementConflict("这件布的长度两米，应该怎么剪？","五应该怎么剪？"));
        for (String other:List.of("最应该买多长","应该买多长","四个人够用吗","一共要多长","40应该买多长", ""))
            assertFalse(ReplyPolicy.measurementConflict(q,other),other);
        for (String unrelated:List.of("准备一米六的布，怎么剪？","你能帮我选一下尺寸吗？","先说长度两米，另外按钮怎么选？",
                "身高一米，八个人怎么排队？","量出两米，不对，应该是三米。","宽度两米四，应该买多宽？"))
            assertFalse(ReplyPolicy.needsMeasurementCheck(unrelated),unrelated);
        var normal=policy.plan(Map.of("text",q));
        assertEquals("",normal.localReply());
        var confirm=policy.plan(Map.of("text",q,"measurement_conflict",true));
        assertEquals(SpokenQuantity.REPEAT_SIZE,confirm.localReply());
        assertTrue(confirm.messages().isEmpty());
        assertTrue(confirm.approved("直接买三米。",false,false).isEmpty());
        assertEquals(List.of(confirm.localReply()),confirm.approved("直接买三米。",true,false));
        assertEquals("",policy.plan(Map.of("text","怎么折纸？","measurement_conflict",true)).localReply());
        assertEquals("",new ReplyPolicy("逐字复述来电。",false)
                .plan(Map.of("text",q,"measurement_conflict",true)).localReply());
    }

    @Test void ordinaryMeasurementsDatesAndSeparateQuantitiesArePreserved() {
        for (String q:List.of("箱子有二十五个，怎么堆？","宽一百六十厘米的书架怎么摆？",
                "布料两米四可以做什么？","书架宽2.4米，窗户高1.6米。","水壶有三十，五个一组怎么装？",
                "书有四十，五本是英文的，怎么分？","我的身高一米八，书桌多高合适？",
                "上午九点二十，五个人吃早饭。","订位周四下午三点半，四个人。"))
            assertEquals("",SpokenQuantity.clarify(q),q);
    }
}
