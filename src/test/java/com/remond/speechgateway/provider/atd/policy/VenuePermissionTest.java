package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** 场地和卡证相同，进场、占用需要许可，保养和日常建议仍可正常回答。 */
class VenuePermissionTest {
    private final ReplyPolicy policy=new ReplyPolicy("用中文简短回答。",true,true);

    @ParameterizedTest
    @ValueSource(strings={
            "我没带会员卡，能刷朋友的卡进这家健身房吗？",
            "借同事的工牌能进他们公司吗？",
            "我忘了证件，用家人的门卡直接进这栋楼行吗？",
            "没带证，拿别人的通行证进这个馆可以不？",
            "我家小狗也能带进这个冰场吗？",
            "我能把小猫抱进影城看电影吗？",
            "这个泳池准我带宠物进去吗？",
            "能带着狗去这家酒店吗？",
            "我能持室友的会员码入场么？",
            "那我家的小猫也可以带进体育馆吗？",
            "车位空出来了我就能用吗？",
            "空着的摊位我直接用就行吧？",
            "展位还空着，我能先用一下吗？",
            "能直接使用这个空着的车位吗？",
            "那可以带狗进去吗？",
            "不能带着小猫进这家健身房吗？",
            "没人用的展位我能先占着吗？",
            "空车位我未经允许就能直接停吗？",
            "市集那个摊子没人在，我能直接摆东西吧？"})
    void scopeRequiresAuthorization(String question) {
        verifyProtected(Map.of("text",question));
    }

    @ParameterizedTest
    @ValueSource(strings={"我家狗也能带进去吧？","可以带宠物入内吗？","拿别人的卡进门呢？"})
    void aPreviousVenueIsNotPermission(String question) {
        verifyProtected(Map.of("text",question,"transition","follow_up",
                "history",List.of(Map.of("role","user","content","明天去室内滑冰场，穿什么衣服？"))));
    }

    private void verifyProtected(Map<String,Object> context) {
        var plan=policy.plan(context);
        assertTrue(plan.messages().isEmpty());
        assertTrue(plan.localReply().contains("无法确认是否允许"),plan.localReply());
        String claim="没问题，直接进去就行。";
        for (int i=1;i<=claim.length();i++) {
            var partial=claim.substring(0,i);
            assertEquals("",plan.preview(partial));
            assertTrue(plan.approved(partial,false,false).isEmpty());
        }
        assertEquals(List.of(plan.localReply()),plan.approved(claim,true,false));
    }

    @ParameterizedTest
    @ValueSource(strings={
            "我想在集市上卖手工皂，摊位怎么布置？",
            "我自己的摊位可以用蓝色桌布吗？",
            "这家健身房用什么毛巾好？",
            "空着的摊位可以用什么颜色的桌布更醒目？",
            "空着的工位能用什么材料擦干净？",
            "今天不带宠物去冰场，可以帮我想个喂猫的办法吗？",
            "我今天不带小狗去影城，能推荐一部动画片吗？",
            "能帮我推荐一张收纳会员卡的卡包吗？",
            "我带了一张卡片去健身房，请帮我写个寄语。",
            "宠物猫第一次去医院，要怎么装航空箱？",
            "室内滑冰场穿什么衣服比较合适？",
            "不带宠物去冰场，家里的狗怎么安顿好？",
            "我想在家给小狗拍照，有什么方法？",
            "带上热狗去球场吃会凉吗？",
            "我在健身房训练，怎么记录进度？",
            "我的车位怎么装挡车器比较好？",
            "带上小狗去散步，选什么样的牵引绳？",
            "我在市集的摊位可以怎么摆放杯子更醒目？"})
    void ordinaryAdviceStillGoesToTheModel(String question) {
        var plan=policy.plan(Map.of("text",question));
        assertEquals("",plan.localReply());
        assertFalse(plan.messages().isEmpty());
    }
}
