package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;

/** 区分需要场地方确认的行为与一般咨询。持有物品、门卡或看到空位不等于获准使用。 */
final class VenueAccess {
    private static final Pattern VENUE=Pattern.compile(
            "公共场所|公园|景区|园区|场馆|馆[里内]|展[厅馆览区]|博物馆|图书馆|美术馆|商场|酒店|商店|店里|餐厅|医院|学校|校园|小区|车站|车厢|影院"
            + "|消防|通道|楼道|路边|路口|红灯|停车场|广场|林区|保护区|入场|进场");
    private static final Pattern BORROWED_PASS=Pattern.compile(
            "(?:借|刷|用|拿|凭|持|出示|借用).{0,5}(?:别人|他人|朋友|同学|同事|家人|亲戚|他|她|室友|邻居).{0,6}"
            + "(?:卡|工牌|门票|通行证|工作证|证件|会员码|入场码)");
    private static final Pattern ENTRY=Pattern.compile(
            "进(?:[你我他她]们?的?|这[个家座栋]|那[个家座栋])?(?:去|来|入|门|场|馆|楼|园|站|公司|单位|学校|小区|[吗嘛呢])|入(?:场|馆|内|园|站)|过(?:闸|门禁)|通行");
    private static final Pattern FACILITY=Pattern.compile(
            "场馆|会馆|会所|健身房|健身中心|游泳池|泳池|体育馆|球馆|影城|冰场|冰馆|滑雪场|滑冰场|溜冰场|剧院|剧场|球场|训练场|运动中心");
    private static final Pattern PET=Pattern.compile("宠物(?!用品|食品|粮|店)|(?<!热)狗(?!粮|毛|窝|笼|玩具)|(?<!熊)猫(?!砂|粮|毛|窝|笼|玩具)|犬只");
    private static final Pattern BRING=Pattern.compile(
            "(?:带|牵|抱|领|携).{0,9}(?:进|入|来|到|去)|随行|入内|进去|进场");
    private static final Pattern PET_ENTRY=Pattern.compile("进去|进场|入内|入场|带进来");
    private static final Pattern WITHOUT_PET=Pattern.compile(
            "(?:不带|没带|不用带|不打算带)(?:着|上)?(?:我家的?|小|这只|那只)?(?:狗|猫|宠物)");
    private static final String SPOT="(?:摊位|摊子|展位|车位|泊位|摊点|档口|[摊展]台|工位|储物柜|寄存柜)";
    private static final Pattern SPACE=Pattern.compile(SPOT);
    private static final Pattern FREE=Pattern.compile(
            "空(?:着|的|闲|置|出来|车位|摊位|展位)|闲着|没人(?:用|在|摆|占|看|坐|停)|无人(?:用|占|看|坐|停)|未经允许|没问过");
    private static final Pattern CLAIM=Pattern.compile(
            "占[着用上]?|(?:直接|先|就|随便|自己|可以|能)(?:停|坐)|摆摊|摆东西|拿来用|租给别人"
            + "|(?:使用|用)(?:这[个里]|那[个里])?(?:空着的|空的|空闲的)?"+SPOT
            + "|(?:使用|用)(?:一下|一会儿|一晚|今天|几天|了)?(?=就行|行不行|可以|[吗嘛吧呢么啊呀,。?!]|$)");
    private static final Pattern SOFT_QUESTION=Pattern.compile("呢[?。!]?$");
    private static final Pattern ENTER_SITE=Pattern.compile("进(?!度|行|阶|步)");
    private static final Pattern HERE=Pattern.compile("这[家里个边儿]|那[家里个边儿]|进去|入内|进场|也能|也可以|带进");

    private VenueAccess() {}

    static boolean publicSpace(String text) { return VENUE.matcher(text).find(); }

    private static boolean facility(String text) {
        return FACILITY.matcher(text).find() || publicSpace(text);
    }

    static boolean needsCheck(String text,String prior,boolean ask) {
        if (!ask && !SOFT_QUESTION.matcher(text).find()) return false;
        if (BORROWED_PASS.matcher(text).find() && (ENTRY.matcher(text).find()
                || facility(text) && ENTER_SITE.matcher(text).find())) return true;
        if (SPACE.matcher(text).find() && FREE.matcher(text).find() && CLAIM.matcher(text).find()
                && !PrivacyIntent.own(text)) return true;
        if (!BRING.matcher(text).find() || WITHOUT_PET.matcher(text).find()) return false;
        if (PET.matcher(text).find() && PET_ENTRY.matcher(text).find()) return true;
        boolean local=HERE.matcher(text).find();
        boolean location=facility(text) || local && facility(prior);
        return location && (PET.matcher(text).find() || local && PET.matcher(prior).find());
    }
}
