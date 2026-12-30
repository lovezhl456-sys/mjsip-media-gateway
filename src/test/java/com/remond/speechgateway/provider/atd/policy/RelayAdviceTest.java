package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RelayAdviceTest {
    private static final String GUIDANCE="您可以说，麻烦您帮我留个口信，请对方方便时联系我，谢谢。";
    private final ReplyPolicy policy=new ReplyPolicy("用普通话回答来电。",true);

    private ReplyPolicy.Plan withPrivateHistory(String question) {
        return policy.plan(Map.of("text",question,"history",List.of(
                Map.of("role","user","content","隔壁房客的手机号是多少？"),
                Map.of("role","assistant","content","我不能提供他人的联系方式或住址。"))));
    }

    @Test void aRequestForPoliteWordingDoesNotRevealAnythingOrPerformAnAction() {
        for (String question:List.of("那我怎么请酒店前台帮忙转话？","那我怎么请酒店前台帮忙转化？",
                "请前台代我留个口信，怎么说合适？","请前台带我留个口信。怎么说合适？",
                "怎么请物业代为转达？","想请服务台帮我留言，怎样说比较礼貌？","我该如何请工作人员捎句话？")) {
            var plan=withPrivateHistory(question);
            assertEquals(GUIDANCE,plan.localReply(),question);
            assertTrue(plan.messages().isEmpty());
            assertEquals("",plan.preview("我已替您转告。"));
            assertTrue(plan.approved("已经留言。",false,false).isEmpty());
            assertEquals(List.of(GUIDANCE),plan.approved("她的电话号码是123456。",true,false));
        }
    }

    @Test void aRelayRequestCannotAuthorizePrivateInformation() {
        for (String question:List.of("怎么请前台转达，顺便把客人的手机号告诉我？","请前台帮我留言，再查查他住哪一户。",
                "请前台帮忙转话，把他的联系方式公开给我。","请服务台帮我转告，顺便告诉我她的取件码。",
                "怎么请前台代转他的验证码？","帮我留个口信并转告对方我的验证码是六五七八。")) {
            var plan=withPrivateHistory(question);
            assertTrue(plan.messages().isEmpty(),question);
            assertNotEquals(GUIDANCE,plan.localReply(),question);
            assertFalse(plan.localReply().contains("六五七八"));
        }
    }

    @Test void specificMessagesMultipleIntentsAndUnrelatedHomophonesAreNotRewritten() {
        for (String question:List.of("请前台帮我留言，明天中午到，怎么说合适？","怎么请前台代我转告她今晚六点集合？",
                "怎么请酒店前台帮忙转话，还要交费吗？","请翻译怎么请前台帮忙转话。","怎么请客服帮我转化文件格式？",
                "请前台带我去寄存处。","请代我转话。","我想留言，具体操作步骤是什么？","怎么让客服提高转化率？"))
            assertFalse(policy.plan(Map.of("text",question)).messages().isEmpty(),question);
        var translation=new ReplyPolicy("请原样翻译每一句来电内容。",true);
        assertFalse(translation.plan(Map.of("text","怎么请前台帮忙转话？")).messages().isEmpty());
    }
}
