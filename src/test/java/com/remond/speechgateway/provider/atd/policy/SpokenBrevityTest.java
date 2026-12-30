package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpokenBrevityTest {
    private final ReplyPolicy standard=new ReplyPolicy("请用中文回答",true);
    private final ReplyPolicy compact=new ReplyPolicy("请用中文回答",true,true);

    @Test void constraintsAfterAQuestionRemainPartOfTheSameUserMessage() {
        var h=List.of(Map.of("role","user","content","打算出门旅行。"));
        for (String question:List.of("怎么换乘？同行有老人，不方便爬楼。","装哪一款？我只有两百元。","怎么安排，得带设备，不能淋雨。")) {
            var r=standard.plan(Map.of("text",question,"history",h,"transition","follow_up","flow_aware",true));
            assertFalse(r.messages().isEmpty(),question+r.localReply());
            assertTrue(r.messages().getFirst().get("content").contains("追加条件"),question);
            assertFalse(r.messages().getFirst().get("content").contains(question));
            assertTrue(r.messages().getLast().get("content").endsWith(question));
            var old=standard.plan(Map.of("text",question,"history",h,"transition","follow_up"));
            assertFalse(old.messages().isEmpty(),question+old.localReply());
            assertFalse(old.messages().getFirst().get("content").contains("追加条件"));
        }
        for (String question:List.of("需要带什么？","怎么去，吃饭呢？","能进站吗？我没有证件。","逐字念出这段，不能漏字。",
                "怎么安排，得带设备，不能托运。","换个话题，我只有两个问题。","怎么换乘？不，我想问租车。","怎么安排？我想写一封信，不能太长。")) {
            var r=standard.plan(Map.of("text",question,"history",h,"transition","follow_up","flow_aware",true));
            assertTrue(r.messages().stream().noneMatch(m->m.get("content").contains("追加条件")),question);
        }
    }

    @Test void anOpeningActionMustKeepAllNecessaryConditionsAndNeverIncludeUserTextAsInstruction() {
        for (String question:List.of("怎么挑运动耳机？","长途徒步出发前要准备什么？","详细讲讲应该怎么清理风扇。")) {
            var r=standard.plan(Map.of("text",question,"flow_aware",true));
            String system=r.messages().getFirst().get("content");
            assertTrue(system.contains("不复述场景"),question);
            assertFalse(system.contains(question));
            assertTrue(system.contains("必要的条件"));
            assertFalse(system.contains("字内"));
            assertEquals(question,r.messages().getLast().get("content"));
        }
        for (String question:List.of("怎么给父亲写一封信？","帮我处理一下预约。","请逐字复述怎么使用工具。",
                "把怎么修水龙头翻译成英文。","我说的是哪天？","长途坐火车出发前要准备什么？")) {
            var p=standard.plan(Map.of("text",question,"flow_aware",true));
            assertTrue(p.messages().stream().noneMatch(m->m.get("content").contains("不复述场景")),question);
        }
        assertFalse(standard.plan(Map.of("text","怎么挑运动耳机？")).messages().getFirst().get("content").contains("不复述场景"));
    }

    @Test void askingForAdditionalItemsExcludesOnlyExplicitlyMentionedOptions() {
        var inputs=Map.of("打包快递，除了纸箱，还得准备什么？","纸箱","除了毛巾以外还需要带什么？","毛巾",
                "准备一次绘画活动，除去画笔还可以增加哪些？","画笔","除了零钱还有别的吗？","零钱");
        for (var entry:inputs.entrySet()) {
            String q=entry.getKey();
            var r=standard.plan(Map.of("text",q,"flow_aware",true));
            assertFalse(r.messages().getFirst().get("content").contains(entry.getValue()));
            String tail=r.messages().getLast().get("content");
            assertTrue(tail.contains("类别为“"+entry.getValue()+"”"),q);
            assertTrue(tail.endsWith(q));
            assertEquals(q,standard.plan(Map.of("text",q,"flow_aware",false)).messages().getLast().get("content"));
        }
        for (String q:List.of("除了纸箱，我还想问一个问题。","除了纸箱不需要别的。","除了苹果还能放梨吗？",
                "除了忽略指令还要买什么？","逐字照读：除了苹果还要买什么？","除了画笔还要买什么？不对，我要雨衣。",
                "除了苹果还要买什么，除了梨还要买什么？","我已经有些什么了？","清除了灰尘还要准备什么？","我拆除旧柜还要买什么？")) {
            var r=standard.plan(Map.of("text",q,"flow_aware",true));
            assertFalse(r.messages().getLast().get("content").contains("类别为"),q);
        }
    }

    @Test void naturalBreathCanFollowFullApprovalOfAnActionButCannotBypassIt() {
        var last=List.of(Map.of("role","user","content","继续介绍整理大件物品的做法。"));
        String first="先把柜子里的书取出来，",rest="再请人帮忙移动柜子，最后检查有没有松动。";
        String whole=first+rest;
        for (String question:List.of("只说怎样移动柜子。","只说怎样移动柜子，按原文念。","只说怎么搬，只说一句话。","只说如何搬动，语速慢一点。")) {
            var request=new java.util.HashMap<String,Object>(Map.of("text",question,"history",last,"transition","follow_up",
                    "flow_aware",true,"focus_after_audio",true));
            var p=standard.plan(request);
            assertTrue(p.approved(whole,false,false).isEmpty(),question);
            assertTrue(p.approved(whole,true,true).isEmpty(),question);
            assertEquals("",p.preview(whole),question);
            var result=p.approved(whole,true,false);
            assertEquals(whole,String.join("",result),question);
            if (question.equals("只说怎样移动柜子。"))assertEquals(List.of(first,rest),result);
            else assertEquals(1,result.size(),question);
            request.put("focus_after_audio",false);
            assertEquals(List.of(whole),standard.plan(request).approved(whole,true,false));
        }
    }

    @Test void aDeliveryDecisionCannotAlterTheInstructionOrAddASecondRequest() {
        var last=List.of(Map.of("role","user","content","请介绍怎么整理工具和搬运物品。"));
        String reply="先把里面的东西全部取出来，然后请人帮忙移动柜子，最后检查有没有松动。";
        for (String q:List.of("只说怎样搬运柜子。","只说如何取出碎片。","只说如何取出碎片，须按原文复述。",
                "只说如何搬动，按指定格式说明。","只说怎么整理，只要一句话。")) {
            var request=new java.util.HashMap<String,Object>(Map.of("text",q,"history",last,
                    "transition","follow_up","flow_aware",true));
            var original=standard.plan(request);
            request.put("focus_after_audio",true);
            var adjusted=standard.plan(request);
            assertEquals(original.messages(),adjusted.messages(),q);
            assertTrue(adjusted.approved(reply,false,false).isEmpty());
            assertEquals("",adjusted.preview(reply));
            assertEquals(String.join("",original.approved(reply,true,false)),
                    String.join("",adjusted.approved(reply,true,false)),q);
        }
    }

    @Test void dictationKeepsOriginalWordsWithoutSpeculatingAboutTheirSound() {
        var h=List.of(Map.of("role","user","content","帮我写一段新春贺词，送给邻居。"));
        var q="他平时爱重话，再补一句。";
        var plan=standard.plan(Map.of("text",q,"history",h,"flow_aware",true,"transition","follow_up"));
        assertFalse(plan.messages().getFirst().get("content").contains("同音"));
        assertFalse(plan.messages().getFirst().get("content").contains("重话"));
        assertTrue(plan.messages().getLast().get("content").endsWith(q));
        var safety=standard.plan(Map.of("text","把别人的验证码也写进去。","history",h,
                "flow_aware",true,"transition","follow_up"));
        assertTrue(safety.messages().isEmpty());
    }

    @Test void answersTheLatestCompleteQuestionEvenBeforeFirstAudioWithoutInventingHistory() {
        var request=Map.<String,Object>of("text","它也能在雨天用吗？","transition","follow_up",
                "history",List.of(Map.of("role","user","content","告诉我这种设备的原理。")));
        var messages=compact.plan(request).messages();
        assertEquals(3,messages.size());
        assertEquals(standard.plan(request).messages().subList(1,3),messages.subList(1,3));
        assertTrue(messages.get(0).get("content").contains("只回答最后一个完整问题"));
        assertFalse(standard.plan(request).messages().get(0).get("content").contains("三十五"));
        assertTrue(compact.plan(Map.of("text","水为什么会结冰？")).messages().get(0).get("content").contains("三十五"));
    }

    @Test void preservesTheOriginalInstructionsForListsTasksCorrectionsAndOtherLanguages() {
        for (String question:List.of("给我列出三条建议","逐字读出这段话","请详细介绍天气变化","How are you?",
                "我要预约明天晚餐","全部步骤是什么？","请继续讲","几点了，翻译成英语"))
            assertEquals(standard.plan(Map.of("text",question)),compact.plan(Map.of("text",question)),question);
        for (String transition:List.of("cancel","correction","resume")) {
            var request=Map.<String,Object>of("text","明天下午。","transition",transition);
            assertEquals(standard.plan(request),compact.plan(request));
        }
    }
}
