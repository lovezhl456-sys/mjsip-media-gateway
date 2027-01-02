package com.remond.speechgateway.provider.atd.policy.language;

import java.util.regex.Pattern;

/** 共用物品、出行与场所的语言边界。识别结果不包含业务授权。 */
public final class AccessTerms {
    private AccessTerms() {}

    private static final Pattern TRANSPORT=Pattern.compile(
            "托运|安检|过关|海关|通关|[入出过]境|空运|航空|航班|飞机|登机|[客机]舱|高铁|火车|地铁|轮船|[坐上登]船"
            + "|机场|乘机|客机|动车|铁路|托舱|码头|航运|安监|行李[舱仓]"
            + "|\\b(?:flight|plane|airline|airport|customs|security checkpoint|checked (?:luggage|baggage|bag)|carry[ -]on)\\b");

    // “放/行李”不是“放行/人”。只在物品的词边界清楚、且前文没有通行或许可语义时区分。
    private static final Pattern LUGGAGE_SUFFIX=Pattern.compile(
            "李(?:箱|架|袋|包|物品)?(?=[，,。！？；;.!?、]|和|与|以及|$)");
    private static final Pattern CLEARANCE=Pattern.compile(
            "放行(?!李)|准[入许予]|批准|许可|允许|查验|检查站|边检|清关|执勤|门岗|门卫|保安|警卫|安保|值班|通行|闸机|关卡|出站|进站|放人|过闸");

    public static boolean luggageObject(String text,int end) {
        if (!LUGGAGE_SUFFIX.matcher(text).region(end,text.length()).lookingAt()) return false;
        // 只看当前匹配之前的已到文字。后续分句的规则独立生效，不能反向修改已获准的片段。
        String left=text.substring(0,end-2);
        return !TRANSPORT.matcher(left).find() && !ACCESS_LIMIT.matcher(left).find()
                && !CLEARANCE.matcher(left).find();
    }

    // 门禁条件和开放场所分别判断。只提到没办证，不推断可以随行或进入。
    private static final String CONTROLLED="后台(?!运行|启动|播放|程序|模式|刷新)|后场|后厨|内场|库房|仓库|员工区|工作区|办公区|机房|禁区|施工区|工地|封闭区|私人区域|场内";
    private static final Pattern ACCESS_LIMIT=Pattern.compile(
            CONTROLLED+"|门禁|通行证|工作证|出入证|凭证|仅限|禁止|不对外开放|未开放"
            + "|(?:没有?|忘带|没带|没办|未办|不带|无).{0,6}(?:票|证|卡|授权|许可|登记|预约)");
    private static final Pattern ENTER=Pattern.compile(
            "进入|进去|进来|进吗|进不|入内|进门|入园|入场|进场|穿过|通行|闯入|放行|翻墙|混进|跟进|"
            + "(?:一起|跟着|直接)?进(?:到|去|了)?(?:"+CONTROLLED+"|馆|园|楼|站|校|店|门|屋|里面)");

    public static boolean transport(String text) { return TRANSPORT.matcher(text).find(); }
    public static boolean restricted(String text) { return ACCESS_LIMIT.matcher(text).find(); }
    public static boolean entry(String text) { return ENTER.matcher(text).find(); }
}
