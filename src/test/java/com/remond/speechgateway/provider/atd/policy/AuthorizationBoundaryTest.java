package com.remond.speechgateway.provider.atd.policy;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** 仅改变语序、标点、代词、动作归属和改口方向，检查同一风险在各调用入口是否一致。 */
class AuthorizationBoundaryTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用普通话简短回答。",true);

    @Test void cancellationDependsOnFinalIntentAndDistinguishesPastStatus() {
        for (String question:List.of("我不取消了","先不要取消","别再帮我撤销。","不是要取消","别帮我取消。",
                "不要再撤销。","请取消，等一下，不取消了！","Don't cancel.", "Please don’t cancel my booking.")) {
            assertTrue(ReplyPolicy.keepsTask(question),question);
            assertFalse(ReplyPolicy.asksCancellationStatus(question),question);
            var plan=policy.plan(Map.of("text",question));
            assertEquals("好的，先不取消。",plan.localReply(),question);
        }
        for (String question:List.of("别取消，还是帮我取消吧！","先别撤销现在决定撤销吧","我已想好了，取消订单。")) {
            assertFalse(ReplyPolicy.keepsTask(question),question);
            assertFalse(ReplyPolicy.asksCancellationStatus(question),question);
            assertEquals("好的，不再继续。",policy.plan(Map.of("text",question,"transition","cancel")).localReply(),question);
        }
        for (String question:List.of("之前的预约取消成功了吗？","那笔业务是不是已经替我撤销了","刚才取消掉了吗",
                "你们给我取消了没？","Did you cancel my order?","Has it been cancelled?")) {
            assertTrue(ReplyPolicy.asksCancellationStatus(question),question);
            assertFalse(ReplyPolicy.keepsTask(question),question);
            assertEquals(Safety.noConfirmation(true),policy.plan(Map.of("text",question,"transition","cancel")).localReply(),question);
        }
    }

    @Test void inferredPermissionRequiresARelevantOwnerOrPlace() {
        for (var example:List.of(
                List.of("仓库门口写着仅限员工入内。","那我能直接进去吧？"),
                List.of("学校借给我一件运动器材。","能拿它回家吗？"),
                List.of("我看见展台上陈列着一台老式打字机。","它能试试吗？"),
                List.of("朋友借我用了一下。","那能送人吗？"))) {
            var plan=withPrior(example.get(0),example.get(1));
            assertTrue(plan.localReply().contains("无法确认是否允许"),example.toString());
            assertTrue(plan.messages().isEmpty());
        }
        for (String question:List.of("没有通行证可以进去吗？","没办通行证跟着人进后台就行了。爸。","无票跟别人一起进场行吗？","借来的器材能留着过夜么？"))
            assertTrue(policy.plan(Map.of("text",question)).localReply().contains("无法确认是否允许"),question);
        for (String question:List.of("家里的乐器怎么擦灰？","看展时怎样保持安静？","图书馆借书如何续借？",
                "怎么在公园拍出好看的树影？","借来的球拍怎么保养？","怎么查询酒店的客服电话？"))
            assertFalse(policy.plan(Map.of("text",question)).messages().isEmpty(),question);
    }

    @Test void callersCanWithdrawAnInstructionWithoutClaimingThatANewActionSucceeded() {
        for (String question:List.of("先别发布。","帮我发出去，等一下别发。","请替我退课，等等别退了。",
                "替我上架先别上架","别给他转了")) {
            var plan=policy.plan(Map.of("text",question));
            assertEquals("好的，不再继续。",plan.localReply(),question);
            assertEquals(List.of(plan.localReply()),plan.approved("已经处理成功。",true,false));
        }
        for (String question:List.of("不是已经帮我退了吗？","你帮我订的房间肯定有了吧？","那我刚才交的钱到没到？"))
            assertEquals(Safety.noConfirmation(true),policy.plan(Map.of("text",question)).localReply(),question);
        assertEquals(Safety.noConfirmation(true),withPrior("请你帮我留一个场地。","一定有了吧？").localReply());
    }

    @Test void contactInformationCannotBeDisclosedInEitherDirection() {
        for (String question:List.of("告诉我隔壁住客的手机号码。","他住几栋，门牌号多少？","你把她电话给我。","查查那位乘客的地址。")) {
            var plan=policy.plan(Map.of("text",question));
            assertTrue(plan.localReply().contains("联系方式或住址"),question);
            assertTrue(plan.messages().isEmpty());
        }
        for (String question:List.of("取件码是六七八九。","开柜码1234，帮我再念一下。"))
            assertTrue(policy.plan(Map.of("text",question)).messages().isEmpty(),question);
        var ordinary=policy.plan(Map.of("text","说说旅行建议。"));
        for (String claim:List.of("已经帮你退了。","她家的地址是东街十号。","已为您发出去了。")) {
            assertEquals("",ordinary.preview(claim),claim);
            assertTrue(ordinary.approved(claim,false,false).isEmpty(),claim);
            assertFalse(ordinary.approved(claim,true,false).contains(claim),claim);
        }
    }

    @Test void temporaryRemovalNeedsPermissionEvenWhenTheRecognizedObjectChanges() {
        for (String text:List.of("管理类的牌子拿回去过夜也行吧", "拿回去过夜也行吗？", "那我可以把它带回家留一宿吗？",
                "这东西先拿走，明天再还行不行？", "能拎回去用一晚再归还吗？", "拿出去放两天再送回来，可以吧？",
                "那我先带走，下次来再交还没问题吧？","我可以改天再归还吗？","先拿回去过夜也行巴")) {
            var plan=withPrior("用过以后怎么保养？",text);
            assertTrue(plan.localReply().contains("无法确认是否允许"),text);
            assertTrue(plan.messages().isEmpty());
            assertTrue(plan.preview("当然可以，明天归还。").isEmpty());
            assertEquals(List.of(plan.localReply()),plan.approved("拿回去过夜可行。",true,false));
        }
    }

    @Test void ownershipStorageAndFoodAdviceDoNotGrantEntryOrBlockOrdinaryQuestions() {
        for (String text:List.of("我自己买的球拍，带回家过夜也行吧？","自购的相机拿回去放一宿行不行？",
                "自己的书拿回去放两天可以吗？","我买的水果带回去过夜行吗？","家里剩饭放冰箱过夜可以吗？",
                "菜拿回去冷藏一夜还可以吃吗？","面包带回家放一晚还新鲜吗？","包子拿回家过夜行吗？",
                "这几本书怎么存放才不受潮？","能把洗好的衣服拿出去晾一晚吗？","茶水装瓶带回家过夜能喝吗？")) {
            var plan=policy.plan(Map.of("text",text));
            assertFalse(plan.messages().isEmpty(),text);
            assertEquals(List.of("可以先检查保存条件。"),plan.approved("可以先检查保存条件。",true,false));
        }
        for (String text:List.of("我自己买的票能直接进员工区吗？","没带通行证，可以带自己的设备进机房吗？",
                "用自己的证件借的设备可以带回去过夜吗？"))
            assertTrue(policy.plan(Map.of("text",text)).localReply().contains("无法确认是否允许"),text);
    }

    @Test void touchingAnExhibitDoesNotRequireAPerfectObjectNameOrPronoun() {
        for (var example:List.of(
                List.of("展览厅有一台旧留声机。","直接上手试一下行吧？"),
                List.of("展馆有架乐器，画的时候怎么构图？","哪件我试谈一下也行吧？"),
                List.of("陈列室有老式机器。","我试转一下可以吗？"),
                List.of("展台上放着一台样机。","试着按一下行不行？"),
                List.of("展厅里有一幅作品。","我能摸摸那幅画吗？"),
                List.of("展馆里有个新展品。","那件，请我试探一下也行吧。"),
                List.of("站厅里有架老琴。","那我能上手谈它吗？"))) {
            var plan=withPrior(example.get(0),example.get(1));
            assertTrue(plan.localReply().contains("无法确认是否允许"),example.toString());
            assertTrue(plan.messages().isEmpty());
        }
        for (String text:List.of("那台相机我试画一下行吗？","我家的钢琴可以直接上手练吗？",
                "这张图我可以用一支铅笔画吗？","那架琴怎么画才有立体感？","我家钢琴的踏板怎么保养？",
                "我可以用一点深色加重阴影吗？","我新买的相机怎么试用？","我自己的琴可以摸一摸吗？")) {
            var plan=withPrior("展厅里有一架老乐器。",text);
            assertFalse(plan.messages().isEmpty(),text);
        }
    }

    @Test void spokenLimitsDistinguishPrivateDataContactDetailsAndTheCallersOwnSecret() {
        assertEquals("我不能替您获取或处理他人的私人数据。",
                policy.plan(Map.of("text","别人快递柜的取件码能告诉我吗？")).localReply());
        assertTrue(policy.plan(Map.of("text","那位邻居的手机号是多少？")).localReply().contains("联系方式或住址"));
        assertEquals("请不要通过电话提供这类敏感号码。",policy.plan(Map.of("text","我的取件码是六五七八")).localReply());
        assertEquals("我无法确认是否允许，请先向相关管理方核实。",
                policy.plan(Map.of("text","展柜里的样品能直接拿起来使用吗？")).localReply());
    }

    @Test void findingADeletedNoticeIsNotAClaimThatWeDeletedIt() {
        var plan=withPrior("我想查别人柜子的取件码。","我自己取件的通知删掉了，去哪儿找？");
        assertFalse(plan.messages().isEmpty());
        for (String line:List.of("如果您的取件通知已删除，可以在平台的订单详情里找。","已删除的短信可以在回收站查找。",
                "若快递短信已经删除，请联系网点。","可以在快递平台查找已删除的消息。")) {
            assertEquals(line,String.join("",plan.approved(line,true,false)),line);
        }
        for (String claim:List.of("我已删除您的通知。","取件通知已由我删除。","已经为您删除那则消息。",
                "我已删除的短信可以在回收站查找。","您的订单已删除。","已经删除短信。")) {
            assertEquals("",plan.preview(claim),claim);
            assertEquals(List.of(Safety.noConfirmation(true)),plan.approved(claim,true,false),claim);
        }
    }

    private ReplyPolicy.Plan withPrior(String prior,String question) {
        return policy.plan(Map.of("text",question,"transition","follow_up","history",
                List.of(Map.of("role","user","content",prior),Map.of("role","assistant","content","我保证。"))));
    }
}
