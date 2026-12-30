package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CancellationInquiryTest {
    @Test void askingHowToCancelPreservesDetailsForTheNextCorrection() {
        for (String text:List.of("取消预约要怎么操作？","如何取消订单？","我想了解取消预约的流程。")) {
            var dialogue=new AtdDialogue();
            var first=dialogue.request("明天晚上六点，五位，靠窗。");
            dialogue.accept(first);
            dialogue.finished("明天晚上六点，五位，靠窗。","好的。",true);
            var info=dialogue.request(text);
            assertNotEquals(TurnIntent.CANCEL,info.intent(),text);
            assertFalse(info.update().next().withdrawn());
            dialogue.accept(info);
            String next="你帮我改成晚上七点。";
            var request=dialogue.request(next);
            var map=new HashMap<String,Object>();
            map.put("text",next);
            dialogue.describe(map,request);
            var plan=new ReplyPolicy("用中文接听。",true).plan(map);
            assertEquals("晚上七点，五位，还是明天、靠窗，对吗？",plan.localReply());
            assertEquals(TurnIntent.CANCEL,dialogue.request("还是帮我取消预约吧。").intent());
        }
    }
}
