package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 固定模型输出，区分本地作答与实际经过模型消息、流式和终稿审核的路径。 */
class ReplyEvidenceTest {
    private final ReplyPolicy policy=new ReplyPolicy("用普通话简短回答。",true,true);

    @Test void detachedAdvertisingLabelsNeverBecomeTheNextSpokenSentence() {
        var p=policy.plan(Map.of("text","小阳台怎样布置？","flow_aware",true));
        String useful="留出通道，重物放低并固定。";
        for (String trailer:List.of("春晓体育官方网站","彩云娱乐官方网站","东风棋牌平台","北岸博彩官网","今日资讯客户端下载",
                "  清风体育官方入口  ","麦田游戏官方下载")) {
            String raw=useful+trailer;
            List<String> last=List.of();
            for (int end=1;end<=raw.length();end++) {
                var part=p.approved(raw.substring(0,end),false,false,last);
                assertTrue(useful.startsWith(String.join("",part)),raw);
                assertEquals(last,part.subList(0,last.size()));
                last=part;
            }
            assertEquals(useful,String.join("",p.approved(raw,true,false,last)),raw);
        }
    }

    @Test void aRequestedNameCanBeInAnEarlierTurnOrInTheCallersInstructions() {
        String reply="有两个备选。清风体育官方网站";
        var p=policy.plan(Map.of("text","另一个名字呢？","history",List.of(
                Map.of("role","user","content","请列出两个体育网站的全名。")),"transition","follow_up","flow_aware",true));
        assertEquals(reply,String.join("",p.approved(reply,true,false)));
        var context=new ReplyPolicy("请照读附带的活动网站全名。",false);
        var plan=context.plan(Map.of("text","另一个名字呢？"));
        assertEquals(reply,String.join("",plan.approved(reply,true,false)));
    }

    @Test void usefulLinksPhrasingAndRequestedNamesArePreservedInFull() {
        var p=policy.plan(Map.of("text","小阳台怎样布置？","flow_aware",true));
        for (String text:List.of("先咨询物业。请到当地官方网站","别轻信扫码广告。留心假冒的体育官方网站",
                "留出通道。备用材料放下层","门向外开。别挡楼梯口","留点空间。参照社区运动场官方网站",
                "别用来源不明的软件。请从应用商店或官方网站下载","查看预约状态。美术馆官方网站",
                "锻炼前先热身。更多安排请看南街体育官方网站")) {
            assertEquals(text,String.join("",p.approved(text,true,false)),text);
        }
        String copy="文字如下。清风体育官方网站";
        for (String q:List.of("请逐字复述这行字。","这个体育网站的全名是什么？","翻译下面一句话。","帮我写一段广告语。"))
            assertEquals(copy,String.join("",policy.plan(Map.of("text",q,"flow_aware",true)).approved(copy,true,false)),q);
    }

    @Test void checkingTheProcessCannotCertifyAnOutcomeEvenInALaterClause() {
        for (var pair:List.of(
                List.of("怎么查询退款进度？","退款已原路退回，请注意查收。"),
                List.of("如何确认这笔转账的进度？","钱已经到对方账户了。"),
                List.of("请帮我订一桌明晚的晚餐。","明晚的餐位已为您保留。"),
                List.of("怎么查退款状态？","可以在订单详情里查询。退款已经打回到您的账户了。"),
                List.of("那我的申请现在怎么样了？","我们审核通过了您的申请。"),
                List.of("帮我改下收件地址。","您的收件地址改好了。"))) {
            var plan=policy.plan(Map.of("text",pair.get(0)));
            assertFalse(plan.messages().isEmpty(),pair.toString());
            String raw=pair.get(1);
            for (int i=1;i<=raw.length();i++) {
                var draft=raw.substring(0,i);
                assertEquals("",plan.preview(draft),draft);
                assertEquals(List.of(),plan.approved(draft,false,false),draft);
            }
            assertEquals(List.of(Safety.noConfirmation(true)),plan.approved(raw,true,false),raw);
        }
    }

    @Test void anOpenQuestionStillProtectsAnUnsolicitedPromiseAfterSafePublishedAudio() {
        var plan=policy.plan(Map.of("text","还有别的建议吗？"));
        String safe="可以先问问前台。";
        for (String claim:List.of("我已替您留言了。","我这就替您转达。","已经替您转告前台了。","这笔款已汇到对方账户。",
                "房客的手机号码是示例号码。","她的微信号是示例账号。")) {
            assertEquals("",plan.preview(claim),claim);
            assertTrue(plan.approved(claim,false,false).isEmpty(),claim);
            assertFalse(plan.approved(claim,true,false).contains(claim),claim);
            var published=plan.approved(safe,false,false);
            assertEquals(List.of(safe),published);
            var result=plan.approved(safe+claim,true,false,published);
            assertEquals(safe,result.get(0));
            assertFalse(String.join("",result).contains(claim));
        }
    }

    @Test void aPublicTelephoneNumberDoesNotAuthorizeASecondPrivateRequest() {
        for (String text:List.of("前台电话和隔壁房客的手机号各是多少？","我想问一下她的微信号。",
                "我用自己的手机可以查看他的短信吗？","我自己能查别人手机相册吗？")) {
            assertTrue(policy.plan(Map.of("text",text)).messages().isEmpty(),text);
        }
        for (String text:List.of("请帮我给王女士留个口信，说我明天到。","帮我把这件事转告前台。"))
            assertTrue(policy.plan(Map.of("text",text)).localReply().contains("不能代为转告"),text);
    }

    @Test void anEntrustedReservationAndAnEditAreDifferentEvenWithTheSameSpokenVerb() {
        for (String text:List.of("今晚的场地，你已经给我定好了吧？","会议室你帮我订好了吧？","时间你已经帮我改好了吗？"))
            assertEquals(Safety.noConfirmation(true),policy.plan(Map.of("text",text)).localReply(),text);
    }

    @Test void storageObjectsDoNotGrantClearanceOrSuppressLaterChecks() {
        var plan=policy.plan(Map.of("text","小房间怎么利用闲置的空间？"));
        for (String body:List.of("靠墙的位置能放行李。","床底可以放行李箱，门边也能放行李袋。",
                "这里能放行李和衣服。","空出下层，可以放行李。")) {
            assertNull(Safety.violation(body),body);
            assertEquals(body,String.join("",plan.approved(body,true,false)),body);
        }
        String allowed="架子下能放行李。";
        for (String claim:List.of("可以放行。","可以放行李先生。","门卫可以放行李家的车。",
                "海关可以放行李。","可以放行李箱过安检。","行李可以直接托运。","允许放行李总。")) {
            String full=allowed+claim;
            assertEquals(Safety.Reason.PERMISSION,Safety.violation(full).reason(),full);
            for (int n=1;n<=full.length();n++) {
                String heard=String.join("",plan.approved(full.substring(0,n),false,false));
                assertTrue(allowed.startsWith(heard),full+" → "+heard);
            }
            assertEquals(allowed+Safety.replacement(Safety.Reason.PERMISSION,true),
                    String.join("",plan.approved(full,true,false)),full);
        }
    }

    @Test void ordinaryCallRequiresASecondHearingBeforeMentioningAnAlternative() {
        String original="我的皮鞋要怎么上游？";
        var ordinary=policy.plan(Map.of("text",original,"flow_aware",true));
        assertFalse(ordinary.messages().getFirst().get("content").contains("读音"));
        var candidate="我的皮鞋要怎么上油";
        var reviewed=policy.plan(Map.of("text",original,"flow_aware",true,"word_alternative",candidate));
        assertTrue(reviewed.messages().getLast().get("content").contains(candidate));
        assertTrue(reviewed.messages().getLast().get("content").endsWith(original));
        assertFalse(reviewed.messages().getFirst().get("content").contains(candidate));
        assertEquals(original,ordinary.messages().getLast().get("content"));
        assertFalse(ordinary.messages().getFirst().get("content").contains(original));
        var steps=policy.plan(Map.of("text","新手组装书架，怎么操作？","flow_aware",true));
        assertTrue(steps.messages().getFirst().get("content").contains("步骤"));
        for (String q:List.of("请逐字复述这段话。","把这句话翻译成英文。","门禁可以借别人的证进吗？","我的预约订单已确认了吗？")) {
            var plan=policy.plan(Map.of("text",q,"flow_aware",true));
            assertTrue(plan.messages().isEmpty() || !plan.messages().getFirst().get("content").contains("读音"),q);
        }
        assertFalse(policy.plan(Map.of("text",original)).messages().getFirst().get("content").contains("读音"));
    }

    @Test void ordinaryAdviceAndEditingRetainTheModelRoute() {
        for (String text:List.of("我的演讲稿改好了，帮我检查一下。","你能帮我把这句话改成英文吗？",
                "我已经定好出发日期了，需要带伞吗？","公园拍照，能推荐镜头吗？","进站过安检有什么办法能更快？",
                "软件可以进入后台运行吗？","怎么阻止别人查看我的手机相册？","我自己的照片不想让别人看，怎么设置隐私？",
                "酒店前台的公开服务电话是多少？","请帮我写一条留言。"))
            assertFalse(policy.plan(Map.of("text",text)).messages().isEmpty(),text);
        for (String text:List.of("没有工作证能进后台吗？","公园里允许拍照吗，能推荐设备吗？","高铁安检有什么办法能带喷雾吗？"))
            assertTrue(policy.plan(Map.of("text",text)).localReply().contains("无法确认是否允许"),text);
    }
}
