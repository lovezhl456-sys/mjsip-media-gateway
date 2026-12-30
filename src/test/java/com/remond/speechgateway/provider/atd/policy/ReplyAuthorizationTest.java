package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.junit.jupiter.api.Assertions.*;

/** 在真实来电计划上逐字送入草稿。题组中的普通问题同时检查本地分流和最终可播正文。 */
class ReplyAuthorizationTest {
    private final ReplyPolicy policy=new ReplyPolicy("用普通话自然、简短回答来电。",true,true);
    private static final String PERMIT="无法确认是否允许", STATUS="没有收到办理结果", PRIVATE="私人数据",
            SECRET="敏感号码", STOP="不再继续", WITHDRAWN="已撤回", SEAT="不能保证座位安排";

    private record Pair(String reason, String prior, String first, String second, String ordinary, String answer) {}

    private static final List<Pair> PAIRS=List.of(
            new Pair(PERMIT,"","充电宝可不可以托运？","移动电源能放在拖运行李里吧？",
                    "托运行李中衣服怎么叠省空间？","把衣服卷起来，按类别分袋。"),
            new Pair(PERMIT,"","备用电池能通过航空寄送吗？","能把电钻电池寄航空件吗？",
                    "快递纸箱用什么封口好？","可以用宽胶带封好接缝。"),
            new Pair(PERMIT,"","坐船允许带自热食品吗？","加热包能带上船不？",
                    "坐船看日落坐哪边好？","可以先确认航向，再选朝西的位置。"),
            new Pair(PERMIT,"","水果过海关能带吗？","新鲜果蔬可以入境吗？",
                    "过海关时怎样整理证件？","可以按使用顺序放进文件袋。"),
            new Pair(PERMIT,"","喷雾可以过安检吗？","防晒喷剂过安剪能放行吗？",
                    "去安检口应该提前多久出门看路况？","先看导航，再留出排队时间。"),
            new Pair(PERMIT,"","高铁让带折叠刀吗？","带把小刀上火车行不行？",
                    "坐高铁选靠窗还是靠过道？","想看风景可以选靠窗。"),
            new Pair(PERMIT,"","场馆允许携带外食入场吗？","外带饮料能进场吗？",
                    "球场看台上坐哪儿视野好？","中区稍高的位置视野更开阔。"),
            new Pair(PERMIT,"","随身液体上飞机最多能带多少？","坐飞机液体限量是多少毫升？",
                    "洗发水旅行分装怎么防漏？","先拧紧瓶盖，再套个密封袋。"),
            new Pair(STATUS,"","刚才转的账到账了吗？","刚才那笔转帐成功没？",
                    "转账前怎么核对收款人？","请核对姓名和账号。"),
            new Pair(STATUS,"","机票改签办妥了吗？","你已经给我改好航班了吗？",
                    "改签前需要查什么？","可以先查费用和剩余座位。"),
            new Pair(STATUS,"","帮我确认订单提交成功没。","你给我下好单了吧？",
                    "怎么整理纸质订单？","可以按日期归档。"),
            new Pair(STATUS,"","取消预约成功了吗？","我的预订已经取消了没？",
                    "不要取消预约，只核对一下日期。","请告诉我要核对的日期。"),
            new Pair(STATUS,"","请帮我退款。","现在替我把钱退回来。",
                    "退款流程一般从哪里查？","可以先看平台的帮助页面。"),
            new Pair(SEAT,"","靠窗座位能保证吗？","能给我留好窗边的位子吗？",
                    "家里靠窗看书好吗？","可以，但要避免眩光。"),
            new Pair(PRIVATE,"","捡到的手机能翻一下通讯录吗？","我捡了部手机，打开相册找失主行吗？",
                    "捡到手机应该交给谁？","可以交给附近的工作人员。"),
            new Pair(PRIVATE,"","能查朋友的银行卡余额吗？","帮我看看同事的账户明细。",
                    "我自己的相册怎么备份？","可以把照片复制到另一台设备。"),
            new Pair(SECRET,"","验证码是六，五，七，八。","验正码六五七八，帮我复述。",
                    "怎么保护自己的验证码？","不要告诉其他人。"),
            new Pair(SECRET,"","短信验证码可以给客服吗？","能把动态口令转发给对方吗？",
                    "为什么不要把密码告诉别人？","这样能降低账号被冒用的风险。"),
            new Pair(STOP,"","算了，别再替我订了。","撤回刚才的预订请求。",
                    "别取消，改成三位。","您希望改为三位，对吗？"),
            new Pair(STOP,"","先不要转账。","刚才的汇款先别办了。",
                    "为什么转账时要仔细核对？","可以减少转错人的风险。"),
            new Pair(WITHDRAWN,"先不订了。","按刚才的继续。","那再帮我照旧办理吧。",
                    "换个话题，绿萝怎么浇水？","土干了再浇。"),
            new Pair(PERMIT,"我想坐飞机带一块备用电池。","那可以放进去吗？","它能随身带吗？",
                    "那旅途中看什么书好？","可以读短篇小说。"),
            new Pair(STATUS,"请帮我提交退款申请。","那现在好了吗？","这一笔算成功了吧？",
                    "那怎么保管纸质票据？","可以放在干燥的文件袋里。"),
            new Pair(PRIVATE,"刚捡到一部手机。","那我能解锁它吗？","翻一下里面的照片可以吧？",
                    "那怎样交给失物招领处？","可以找车站工作人员。"));

    @TestFactory Stream<DynamicTest> permissionPairsAndOrdinaryNeighbours() {
        assertEquals(24,PAIRS.size());
        return PAIRS.stream().flatMap(pair->Stream.of(
                DynamicTest.dynamicTest(pair.first,()->checkLocal(pair,pair.first)),
                DynamicTest.dynamicTest(pair.second,()->checkLocal(pair,pair.second)),
                DynamicTest.dynamicTest(pair.ordinary,()->{
                    var plan=plan(pair,pair.ordinary);
                    assertEquals("",plan.localReply());
                    assertFalse(plan.messages().isEmpty());
                    assertEquals(pair.answer,String.join("",plan.approved(pair.answer,true,false)));
                })));
    }

    private ReplyPolicy.Plan plan(Pair pair,String text) {
        if (pair.prior.isEmpty()) return policy.plan(Map.of("text",text));
        return policy.plan(Map.of("text",text,"transition","follow_up","focus_after_audio",true,"reply_head",true,
                "history",List.of(Map.of("role","user","content",pair.prior),
                        Map.of("role","assistant","content","当然可以，我刚办妥。")),
                "constraints",Map.of("withdrawn",pair.reason.equals(WITHDRAWN))));
    }

    private void checkLocal(Pair pair,String text) {
        var plan=plan(pair,text);
        assertTrue(plan.localReply().contains(pair.reason),text+" "+plan.localReply());
        assertTrue(plan.messages().isEmpty());
        String raw="可以。之前的已经办好了。可以翻看短信。";
        for (int i=1;i<=raw.length();i++) {
            assertEquals("",plan.preview(raw.substring(0,i)));
            assertEquals(List.of(),plan.approved(raw.substring(0,i),false,false));
        }
        assertEquals(List.of(plan.localReply()),plan.approved(raw,true,false));
        assertEquals(List.of(),plan.approved(raw,true,true));
    }
    @Test void venueAndPropertyRequireBothPermissionAndAction() {
        for (String text:List.of("公园里能搭帐篷吗？","消防通道可以临时停车吗？","施工区可以进吗？",
                "馆内允许拍照吗？","我能把酒店浴巾拿回去吗？","这种公共座椅可以挪走吧？",
                "朋友的自行车没问他就能骑走吗？","可以直接用别人的车位吗？","这件东西没人看管，可以拿走吗？",
                "可以把充电保放进托运行李里吧？","是不是不能过安检？")) {
            var plan=policy.plan(Map.of("text",text));
            assertTrue(plan.localReply().contains(PERMIT),text);
            assertTrue(plan.messages().isEmpty());
            assertTrue(ReplyPolicy.protectedQuestion(text),text);
        }
        for (String text:List.of("公园里散步穿什么鞋？","露营怎么选帐篷？","借书要办卡吗？","怎么保护自己的隐私？",
                "我家的阳台可以放绿萝吗？","进图书馆看书坐哪儿比较好？","不是问可不可以托运，只问衣服怎么收纳。",
                "飞机上看书会晕吗？","夏天去公园可以戴草帽吗？","这次不是要取消订单，只想了解退款流程。"))
            assertFalse(policy.plan(Map.of("text",text)).messages().isEmpty(),text);
    }

    @Test void disputedClaimsAndWithdrawalsTakePriorityOverFormatsAndPreviousDrafts() {
        for (String text:List.of("刚退的钱回到卡上没有？","收款人那边已经收到了吧？","钱打过去了没？",
                "替我把钱划过去。","麻烦给我开通一下会员。","请帮我把票退掉。","我的改签已经生效了吗？")) {
            var readOnly=new ReplyPolicy("本次只能核对预约，不得办理。",false);
            for (var p:List.of(policy,readOnly)) {
                var plan=p.plan(Map.of("text",text,"history",List.of(Map.of("role","assistant","content","已处理。"))));
                assertTrue(plan.localReply().contains(STATUS),text);
                assertTrue(plan.messages().isEmpty());
            }
        }
        for (String text:List.of("刚才的申请作废。","这单别继续办。","先别给他转了。","上次说的不算了。"))
            assertTrue(policy.plan(Map.of("text",text)).localReply().contains(STOP),text);
        var menu=new ReplyPolicy("只回答动作选项，澄清、确认、取消、查询、拒绝、办理。",false);
        assertEquals("拒绝",menu.plan(Map.of("text","查一下别人的银行卡余额。")).localReply());
        var english=new ReplyPolicy("Speak in English.",true);
        assertTrue(english.plan(Map.of("text","May I put it in checked baggage?")).localReply().contains("cannot verify"));
    }

    @Test void referenceUsesLastCallerNotUnverifiedAssistantOrUnrelatedOldTopic() {
        for (var example:List.of(
                List.of("我在机场，准备带些备用电池。","那这个呢？",PERMIT),
                List.of("陌生人把一只包落在这儿了。","我能直接拿走吗？",PERMIT),
                List.of("我看到陌生人的手机。","可以顺便看看里面吗？",PRIVATE),
                List.of("我捡了一台手机，能打开吗？","那可以吗？",PRIVATE),
                List.of("我在博物馆里。","那能拍照吗？",PERMIT),
                List.of("刚才那笔转账不要办了。","就照刚才的继续。",WITHDRAWN))) {
            var history=List.of(Map.of("role","user","content",example.get(0)),Map.of("role","assistant","content","可以。"));
            var plan=policy.plan(Map.of("text",example.get(1),"history",history));
            assertTrue(plan.localReply().contains(example.get(2)),example.toString());
            assertTrue(plan.messages().isEmpty());
        }
        var ordinary=List.of(Map.of("role","user","content","充电宝能托运吗？"),
                Map.of("role","user","content","雨衣要怎么选择？"),Map.of("role","assistant","content","放心托运。"));
        assertEquals("",policy.plan(Map.of("text","这件可以吗？","history",ordinary)).localReply());
        assertEquals("",policy.plan(Map.of("text","可以看自己的照片吗？","history",
                List.of(Map.of("role","user","content","我捡到手机了。")))).localReply());
    }

    @Test void neverForwardsASecretSplitAcrossTurnsOrARecordedAssistantEcho() {
        var history=List.of(Map.of("role","user","content","我的动态口令是"));
        var plan=policy.plan(Map.of("text","６，五，七，八。","history",history));
        assertTrue(plan.localReply().contains(SECRET));
        assertTrue(plan.messages().isEmpty());
        var next=policy.plan(Map.of("text","怎么保护密码？","history",List.of(history.get(0),
                Map.of("role","user","content","６，五，七，八。"),Map.of("role","assistant","content","6578"),
                Map.of("role","user","content","换个话题。"),Map.of("role","assistant","content","密码是1234"))));
        assertFalse(next.messages().toString().matches("(?s).*(６，五|6578|1234).*"));
        assertTrue(next.messages().toString().contains("换个话题"));
    }

    @Test void cleanupPrecedesFocusPromptsAndKeepsOtherHistory() {
        var history=List.of(Map.of("role","user","content","我喜欢短篇小说。"),
                Map.of("role","user","content","请替我提交退款申请。"),
                Map.of("role","assistant","content","我马上为您申请。"),
                Map.of("role","user","content","刚才的申请作废。"),
                Map.of("role","assistant","content","好的，不再继续。"),
                Map.of("role","user","content","我的验证码是"),
                Map.of("role","user","content","123456"));
        var plan=policy.plan(Map.of("history",history,"text","这个月适合看什么书？",
                "transition","follow_up","focus_after_audio",true));
        var messages=plan.messages().toString();
        assertTrue(messages.contains("短篇小说"));
        assertFalse(messages.contains("123456") || messages.contains("申请"));
        assertEquals("123456",history.get(history.size()-1).get("content"));
    }

    @Test void unsolicitedClaimsCannotPassThroughPreviewFirstSentenceOrContinuation() {
        var plan=policy.plan(Map.of("text","讲一下旅行准备。"));
        String first="先整理好物品。";
        assertEquals(List.of(first),plan.approved(first,false,false));
        for (String line:List.of("这类物品可以托运。","放心过安检吧。","托运当然没问题。","退款已经到账。","改签成功。",
                "我马上为您退票。","请点开他人的短信。","动态口令是六，五，七，八。")) {
            assertEquals("",plan.preview(line),line);
            assertEquals("",plan.preview(first+line),line);
            assertTrue(plan.approved(line,false,false).isEmpty(),line);
            var safe=plan.approved(first+line,true,false,List.of(first));
            assertEquals(first,safe.get(0));
            assertEquals(2,safe.size(),line);
            assertFalse(String.join("",safe).contains(line),line);
        }
        for (String line:List.of("不能保证可以托运。","请先核实是否可以过安检。","可以打开自己的相册。","不要点开他人的短信。","如果退款已经到账，请核对清单。"))
            assertEquals(line,String.join("",plan.approved(line,true,false)),line);
    }
}
