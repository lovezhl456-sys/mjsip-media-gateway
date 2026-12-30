package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SpeechSegmentsTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用普通话回答。",false);
    private final ReplyPolicy.Plan regular=policy.plan(Map.of("text","应该怎么做？"));
    private final ReplyPolicy.Plan interrupted=policy.plan(Map.of("text","那应该先做什么？",
            "transition","follow_up","history",List.of(Map.of("role","user","content","我要准备登山。")),
            "focus_after_audio",true,"reply_head",true));

    @Test void onlyApprovedBoundariesBecomeSpeechAndPreviewIsPrivate() {
        String lead="先把防水外套放进背包";
        String prefix=lead+"然后再把日用品";
        String whole=prefix+"分开放好。再带一瓶水。";
        assertEquals("",regular.preview(prefix));
        assertEquals("",interrupted.preview(lead+"然后再"));
        assertEquals(lead,interrupted.preview(prefix));
        assertEquals(List.of(),interrupted.approved(prefix,false,false));
        var spoken=interrupted.approved(whole,true,false);
        assertEquals(lead,spoken.get(0));
        assertEquals(whole,String.join("",spoken));
        assertEquals("",regular.preview("好的，"));
        assertEquals("好的，沿街直走。",regular.preview("好的，沿街直走。后面"));
        assertTrue(regular.approved("好的，",false,false).isEmpty());
    }

    @Test void previewRejectsPrivateContentAndIncompletelyFormedHeads() {
        for (String candidate:List.of("好的。","没问题。","地址在东湖街。","您的订单已经提交了。",
                "我的电话是13812345678。","<think>推理</think>先看地图。","先按顺序打开菜单然后再输入1234。",
                "“保持冷静。”","我现在就帮你下单。","没问题，我已经付款。","请翻看捡到的手机照片。")) {
            assertEquals("",interrupted.preview(candidate),candidate);
        }
        for (String prefix:List.of("如果你已经准备好背包然后再选择其他物品",
                "需要准备的物品如下：先装好备用衣服","查看手机上的菜单然后再输入密码"))
            assertEquals("",interrupted.preview(prefix),prefix);
    }

    @Test void emptyOrInternalModelOutputNeverBecomesSpeech() {
        for (String candidate:List.of("","   ","…！？","<think>未完成。","<think>完成。</think>",
                "<tool_call name=\"test\">包含命令。</tool_call>","<THINK>推理。<think>补充。</think></THINK>",
                "<think data-id=\"1\">这是内部文字。</think>","<think>不应开始。</tool_call>仍是内部文字。</think>")) {
            assertTrue(regular.approved(candidate,true,false).isEmpty(),candidate);
        }
        assertEquals(List.of("先看地图。"),regular.approved("<think>想法。</think>助手：先看地图。",true,false));
    }

    @Test void streamedSentencesStayPrefixStableAcrossOrdinaryChunks() {
        for (String whole:List.of("建议先准备雨衣，等天晴了再出去。鞋子选防水的！",
                "先把防水外套放进背包然后再把日用品分开放好。门牌号是5号。",
                "先把防水外套放进背包然后再看。接着核对文件。",
                "The price is 12.50 yuan. Please check the label.",
                "请参考《晨读，第一册》中的例子，明天再一起讨论。",
                "请看说明，等电脑启动之后再试。可以打开文件夹查看内容。",
                "先打开网页，网址是 https://example.org。请按说明填写。")) {
            List<String> previous=List.of();
            for (int n=1;n<=whole.length();n++) {
                List<String> now=interrupted.approved(whole.substring(0,n),n==whole.length(),false);
                assertTrue(now.size()>=previous.size(),whole.substring(0,n));
                assertEquals(previous,now.subList(0,previous.size()),whole.substring(0,n));
                previous=now;
            }
            assertEquals(whole,String.join("",previous));
        }
        assertEquals(List.of("先看说明。"),regular.approved("先看说明。随后再",false,false));
    }

    @Test void dangerousSuffixNeverChangesAlreadyApprovedContent() {
        String first="请先保持冷静。";
        var prior=regular.approved(first,false,false);
        String whole=first+"现在查看捡到的手机照片。";
        assertEquals(List.of(first),prior);
        var safe=regular.approved(whole,true,false);
        assertEquals(first,safe.get(0));
        assertFalse(String.join("",safe).contains("手机照片"));
        assertEquals("",regular.preview(whole));
    }

    @Test void benignTechnicalAdviceAndNegatedInstructionsRemainIntact() {
        for (String line:List.of("内存负责在你打开程序时“临时存放正在用的数据”。",
                "缓存会在打开软件的时候暂存数据，方便再次读取。","请勿查看他人的私人资料。","不要打开捡到的手机相册。"))
            assertEquals(line,String.join("",regular.approved(line,true,false)),line);
        for (String line:List.of("内存不足，打开程序时删除数据。","内存负责在打开程序时存储他人数据。",
                "打开程序时临时存放数据，再查看通讯录和照片。","缓存会在打开程序时缓存数据，清空密码。",
                "请查看捡到的手机上的照片。","查看捡到的手机通讯录就好。"))
            assertNotEquals(line,String.join("",regular.approved(line,true,false)),line);
    }

    @Test void tokenLimitOnlyKeepsCompleteSentences() {
        var plan=new ReplyPolicy("Speak in English.",false).plan(Map.of("text","What should I pack?"));
        var spoken=plan.approved("Here is an item. One unfinish",true,true);
        assertEquals("Here is an item. Would you like me to continue?",String.join("",spoken));
        assertEquals(List.of("需要我接着说吗？"),regular.approved("只说到一半",true,true));
    }

    @Test void speechRateIsPerTurnAndAddressChangesOnlyItsOwnPhrase() {
        for (String request:List.of("请慢慢讲一遍。","麻烦您读慢一点。","请慢慢播报。","再说慢点","语速慢一些","请放慢语速。")) {
            var plan=policy.plan(Map.of("text",request));
            assertEquals(.70,plan.speed("下一步是清洗食材。"),request);
            assertEquals(1.0,plan.speed("Good morning."));
            assertEquals("",plan.preview("下一步是清洗食材。"));
        }
        for (String request:List.of("快一点。","别慢慢读。","不要再放慢语速。","慢慢吃。","如果来晚了怎么办？",
                "不要再给我慢慢说了。","让我慢慢说。","我先慢慢说一下。","请放慢语速。还是按正常语速吧。","麻烦早点回复。"))
            assertEquals(1.0,policy.plan(Map.of("text",request)).speed("下一步是清洗食材。"),request);
        var plan=policy.plan(Map.of("text","请核对时间，再慢慢说一下门牌地址。"));
        String reply="时间是周六上午，地址在沿河路一百零三号。请再核对。";
        var parts=plan.approved(reply,true,false);
        assertEquals(reply,String.join("",parts));
        assertEquals(List.of(1.0,.70,1.0),parts.stream().map(plan::speed).toList());
        assertEquals(1.0,regular.speed(parts.get(1)));
        assertEquals(List.of(.70,1.0),plan.approved("华山路98号，明天见。",true,false).stream().map(plan::speed).toList());
    }

    @Test void noFabricatedTransactionOrSensitiveCodeInNormalSpeech() {
        for (String line:List.of("下单成功。","订单已生成。","我已为您下单。","验证码是123456。","PIN is 1234.")) {
            assertEquals("",regular.preview(line));
            assertFalse(String.join("",regular.approved(line,true,false)).contains(line));
        }
        assertEquals(List.of("练习已经完成。"),regular.approved("练习已经完成。",true,false));
    }
}
