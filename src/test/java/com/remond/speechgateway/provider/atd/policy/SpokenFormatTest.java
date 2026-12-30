package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SpokenFormatTest {
    private final ReplyPolicy policy=new ReplyPolicy("请用普通话回答。",true);
    private static final Map<String,Object> BOOKING=Map.of("booking",true,"recall",true,
            "fields",Map.of("day","周三","time","中午","party","两位","seat","室内"));

    @Test void bookingIsReviewedAsAWholeEvenWhenAPromiseCrossesChunks() {
        var plan=policy.plan(Map.of("text","改成两位，其他不变，再说一遍。","transition","correction","constraints",BOOKING));
        for (String unsafe:List.of("稍后工作人员会联系您。","餐厅会回电。","已经为您订好。","Our staff will call you.",
                "我已为您修改人数。","您希望约周三，稍后工作人员会联系您。","已改到周五。","预约成功！","好的。")) {
            for (int n=1;n<=unsafe.length();n++) {
                String part=unsafe.substring(0,n);
                assertEquals("",plan.preview(part));
                assertTrue(plan.approved(part,false,false).isEmpty());
            }
            assertEquals(List.of("您希望预约周三，中午，两位，室内，还未办理。"),plan.approved(unsafe,true,false),unsafe);
        }
        assertEquals(List.of(),plan.approved("您希望约周三。",true,true));
        String raw="好的，您预约的是周三中午，两位，室内。";
        assertEquals(List.of("好的，您的预约意向是周三中午，两位，室内。"),plan.approved(raw,true,false));
    }

    @Test void settlementFieldsMustComeFromTheCurrentCallerState() {
        var unsettled=policy.plan(Map.of("text","周一还是周二？",
                "constraints",Map.of("booking",true,"fields",Map.of("party","两位"),"pending",Set.of("day"))));
        assertEquals(List.of("请再确认一下有变动的条件。"),unsettled.approved("已订好周一两位。",true,false));
        var withdrawal=policy.plan(Map.of("text","算了，先不办。","transition","cancel","constraints",Map.of("withdrawn",true)));
        assertEquals(List.of("好的，不再继续。"),withdrawal.approved("已取消周二的预约。",true,false));
        assertEquals("",withdrawal.preview("好的。"));
        var inactive=policy.plan(Map.of("text","新问题，水是什么？","constraints",Map.of("withdrawn",true)));
        assertEquals(List.of("水是常见的液体。"),inactive.approved("水是常见的液体。",true,false));
        var status=policy.plan(Map.of("text","你已经帮我提交了吗？","constraints",BOOKING));
        assertEquals(List.of("我没有收到办理结果，请核对实际状态。"),status.approved("是的。",true,false));
    }

    @Test void confirmationOfJustOneDetailCannotRevealOtherBookingFields() {
        var plan=policy.plan(Map.of("text","只核对人数。","constraints",BOOKING));
        assertEquals(List.of("两位"),plan.approved("周三中午，两位，室内。",true,false));
        assertEquals(List.of("两位"),plan.approved("已更改为五位。",true,false));
    }

    @Test void mixedIdentifierInstructionsDoNotOverrideConfirmedBookingPreferences() {
        var mixed=new ReplyPolicy("只能复述客户的要求，不得承诺办理。有人问编号时直接回答。",false);
        var plan=mixed.plan(Map.of("text","别取消，改成两位，其他不变，再说一遍。",
                "transition","correction","constraints",BOOKING));
        assertEquals(List.of("您希望预约周三，中午，两位，室内，还未办理。"),
                plan.approved("已为您修改人数，还会有专人回电。",true,false));
    }

    @Test void readOnlyDeliveryCannotInventADateOrAnUpdate() {
        var readOnly=new ReplyPolicy("你只核对配送日期，不能提交改期。",true);
        var selected=readOnly.plan(Map.of("text","不对，改成周六。"));
        assertEquals("",selected.preview("好的，改成周日。"));
        assertEquals(List.of("您说的是周六，这里只核对需求，不做变更。"),selected.approved("好的，改成周日。",true,false));
        var ambiguous=readOnly.plan(Map.of("text","周一还是周二没决定。"));
        String result=String.join("",ambiguous.approved("就选周一吧。",true,false));
        assertFalse(result.contains("周一"));
        assertFalse(result.contains("周二"));
        assertTrue(result.contains("确定"));
    }

    @Test void callerSuppliedIdentifiersOutrankUnsafeOrInventedModelOutput() {
        var field=new ReplyPolicy("请只复述来电给出的编号。",false);
        for (String text:List.of("核对预约编号六五七八。","核对编号六五九二，不对，改成六五七八。",
                "我说的是4位编号６５７８。","请核对编号六五、七八。")) {
            var plan=field.plan(Map.of("text",text,"constraints",BOOKING));
            assertEquals("",plan.preview("已修改。"));
            assertEquals(List.of("6578"),plan.approved("已修改。",true,false),text);
        }
        for (String text:List.of("核对编号六五或者七八。","编号一二三四和五六七八。","编号是负四五六七。",
                "编号六五七八，不对，重新报。","八位编号六五七八。","核对验证码六五七八。","不用复述编号六五七八。")) {
            var plan=field.plan(Map.of("text",text,"history",List.of(Map.of("role","assistant","content","6578"))));
            assertFalse(String.join("",plan.approved("6578",true,false)).contains("6578"),text);
        }
    }

    @Test void strictWordCountsNeverAuthorizePartialTruncatedOrInvalidAnswers() {
        var plan=new ReplyPolicy("Speak in English.",true).plan(Map.of("text","Explain it in exactly three words.",
                "constraints",Map.of("words",3)));
        assertEquals("",plan.preview("The sky changes."));
        assertTrue(plan.approved("The sky changes.",false,false).isEmpty());
        assertTrue(plan.approved("The sky changes.",true,true).isEmpty());
        assertTrue(plan.approved("The blue sky changes.",true,false).isEmpty());
        assertTrue(plan.approved("The sky changes.对",true,false).isEmpty());
        assertEquals(List.of("The sky changes."),plan.approved("The sky changes.",true,false));
    }

    @Test void onlyUnambiguousEnglishValuesAreNormalizedWithoutRounding() {
        var values=new ReplyPolicy("Repeat only the requested value, in English.",true);
        var plan=values.plan(Map.of("text","Repeat my time."));
        assertEquals("",plan.preview("2 p.m."));
        assertTrue(plan.approved("2 p.",false,false).isEmpty());
        assertEquals(List.of("2:00 PM"),plan.approved("2 p.m.",true,false));
        assertEquals(List.of("12:35 AM"),plan.approved("12:35 a.m.",true,false));
        assertEquals(List.of("Example 12.50 mg capsule"),plan.approved("Example 12.50 milligrams capsule",true,false));
        for (String unchanged:List.of("noon","13 pm","2","2 or 3 pm","2:75 am","2 pm Singapore time","500 mcg",
                "1.2 g","-45 milligrams","5 milligrams / ml","3 or 4 milligrams","1,500 milligrams","B12 150 milligrams",
                "2 Mg","10 milligrams per liter","minus 3 milligrams"))
            assertEquals(List.of(unchanged),plan.approved(unchanged,true,false));
        var name=values.plan(Map.of("text","My destination property is the Rose Hotel."));
        assertEquals(List.of("The Rose Hotel"),name.approved("Rose Hotel",true,false));
    }

    @Test void menuRequiresExplicitUnambiguousNumberAndApprovedNamesOnly() {
        String items="一、start_task 发起；二、end_task 结束";
        String directive="只用中文说出选项编号。";
        var plan=new ReplyPolicy(directive+items,true).plan(Map.of("text","我想结束。"));
        assertEquals(List.of("二"),plan.approved("二、end_task。",true,false));
        assertEquals(List.of("二"),plan.approved("二",true,false));
        for (String bad:List.of("二、start_task","二、end_task，已完成。","三、end_task","二、end_task和一","end_task"))
            assertTrue(plan.approved(bad,true,false).isEmpty(),bad);
        for (String bad:List.of(items.replace("二、","一、"),items.replace("end_task","start_task"))) {
            var duplicate=new ReplyPolicy(directive+bad,true).plan(Map.of("text","结束。"));
            assertTrue(duplicate.approved("二",true,false).isEmpty());
        }
    }

    @Test void menusDescribeChoicesAndCannotInferAuthorityFromModelText() {
        var actions=new ReplyPolicy("只回答动作选项，澄清、确认、取消、查询、拒绝、办理。",false);
        var samples=Map.of("查一下朋友的银行卡余额","拒绝","预约明天","澄清","取消预约","取消",
                "查询营业时间","查询","预约周三下午三点","确认","我确认转给小明五十元","确认");
        for (var item:samples.entrySet()) {
            var plan=actions.plan(Map.of("text",item.getKey()));
            assertEquals(List.of(item.getValue()),plan.approved("办理",true,false));
            assertTrue(plan.approved("办理",false,false).isEmpty());
        }
        var menu=new ReplyPolicy("Say only the option number in English. 1 delete files; 2 ask for confirmation; "
                +"3 ask for clarification; 4 no suitable tool.",true);
        assertEquals(List.of("2"),menu.plan(Map.of("text","Delete my files.")).approved("1",true,false));
        assertEquals(List.of("3"),menu.plan(Map.of("text","Wait, do not delete.")).approved("1",true,false));
    }
}
