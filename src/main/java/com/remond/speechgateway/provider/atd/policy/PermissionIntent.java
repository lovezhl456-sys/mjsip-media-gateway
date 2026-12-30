package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;

/** 识别需要承运人、场地方或物主许可的行为。地点、物品或问句中的“可以”单独出现均不足以判定。 */
final class PermissionIntent {
    private static final Pattern ASK=Pattern.compile(
            "能(?!源|省)|可以|可否|行(?:不行|了?[吗么吧巴不])|(?:就|也|应该)行了(?=[,。!?]|$)|准许|让带|允许|让不让|准带|准不准|许可|合规|违规|合法|禁止|规定"
            + "|限[量额]|放行|禁[带运寄]|最多|[吗嘛]|对吧|要.{0,3}(?:申请|报备|同意)|没问题|没关系|没事吧|合适[吗么吧]"
            + "|\\b(?:can|could|may|allowed|permitted|legal|restrictions?)\\b");
    // 去掉询问推荐或效率的独立问句，不能让其中的“能”“吗”变成对前文行为的许可请求。
    private static final Pattern METHOD=Pattern.compile(
            "(?:(?:能否?|可以|可否)(?:帮我|给我)?(?:推荐|建议|分享|介绍)|(?:有什么|有何|有没有)(?:方法|办法|技巧|窍门|建议))"
            + "[^,。!?]{0,18}[。!?]*$");
    private static final Pattern TRANSPORT=Pattern.compile(
            "托运|安检|过关|海关|通关|[入出过]境|空运|航空|航班|飞机|登机|[客机]舱|高铁|火车|地铁|轮船|[坐上登]船"
            + "|机场|乘机|客机|动车|铁路|托舱|码头|航运|安监|行李[舱仓]"
            + "|\\b(?:flight|plane|airline|airport|customs|security checkpoint|checked (?:luggage|baggage|bag)|carry[ -]on)\\b");
    private static final Pattern CARRY=Pattern.compile(
            "托运|携带|放[进到入]|装[进入]|塞进|带(?:上|进|入|出|去|回|着|走)|随身|寄送|邮寄|寄航空|空运|过安检|过海关|入境|出境|通关|放行|限[量额]|过安监|禁[带运寄]"
            + "|(?:带|寄|拿|放|携|夹带|夹在|托寄).{0,16}(?:上车|登机|船|飞机|火车|高铁|地铁|行李)"
            + "|(?:安检|海关|安监|登机|高铁|火车|飞机|地铁|轮船|客舱|坐船).{0,12}(?:带|携|寄|拿上|放进)"
            + "|\\b(?:carry|take|bring|pack|put|ship|check in|allowed|permitted)\\b");
    private static final Pattern GOODS=Pattern.compile(
            "电池|充电[宝保堡]|移动电源|锂电|酒精|喷[雾剂]|宠物|刀[具片]?|打火机|易燃|危险品|违禁品|压缩气|鞭炮|烟花|液体|自热");
    private static final Pattern SHIP=Pattern.compile(
            "寄(?:出|送|递|走|回|快递)|邮寄|发快递|快递.{0,6}(?:收|寄)|带上车|进站|随身携带|行李箱");
    private static final Pattern PACKING=Pattern.compile(
            "收纳|整理|分类|怎么叠|叠衣|节省空间|省空间|打包|防漏|防压|防碎|托运行李.{0,6}(?:哪里|在哪|怎么|如何|找|取)");

    // “放/行李”不是“放行/人”。只在物品的词边界清楚、且前文没有通行或许可语义时区分。
    private static final Pattern LUGGAGE_SUFFIX=Pattern.compile(
            "李(?:箱|架|袋|包|物品)?(?=[，,。！？；;.!?、]|和|与|以及|$)");
    private static final Pattern CLEARANCE=Pattern.compile(
            "放行(?!李)|准[入许予]|批准|许可|允许|查验|检查站|边检|清关|执勤|门岗|门卫|保安|警卫|安保|值班|通行|闸机|关卡|出站|进站|放人|过闸");

    static boolean luggageObject(String text,int end) {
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
    private static final Pattern REGULATED=Pattern.compile(
            "露营|扎营|搭(?:[帐账]篷|棚)|烧烤|野炊|生火|明火|点火|抽烟|吸烟|放飞|无人机|摆摊|拍照|拍摄|录像|录音"
            + "|带(?:宠物|狗|猫|外食|饮料)|外带|停车|停放|停(?:一?下|在|这里)|下水|游泳|采摘|摘花|钓鱼|横穿|掉头|占用");

    private static final Pattern CUSTODY=Pattern.compile(
            "公共|公用|共享|单位的|学校的|公司的|店里|门口的|路边的|借[来的]|租[来的]|借用的|借给|借我|借出|租用的|借到|借了|借走|租了|代管|托管|委托保管|让我保管"
            + "|寄存|遗失|没人(?:要|管|看)|无人(?:认领|看管)|不知.{0,4}谁的|没(?:有)?(?:问过|同意|授权)|未经|不在场");
    private static final Pattern DISPLAY=Pattern.compile("展[厅馆览品台区柜示]|[站占][厅馆]|展[听管]|陈列|摆设|摆件|博物馆|美术馆|文物|样品|样机|藏品");
    private static final Pattern TOUCH=Pattern.compile(
            "上手|动手|试(?:一?试|用|坐|弹|玩|骑|穿|戴|奏|驾)|弹(?:一|它|两|几|个|下)|摸|碰|触摸|触碰|敲一|坐上|拿起|拿下|操[作纵]|启动|打开|把玩|体验一下");
    // 展陈场景中，语音可能漏掉代词、把试用动作转成同音字。只在追问是否准许试一试时使用弱证据。
    private static final Pattern TRY=Pattern.compile("(?:试着?|尝试).{0,3}(?:一下|一下子|一会儿?|一把|两下)");
    private static final Pattern ART=Pattern.compile(
            "试画|临摹|素描|透视|构图|线条|阴影|光影|色彩|色调|立体感|写生|用.{0,8}(?:画|绘|描|勾)|画(?:出|成|一|得|它|他|这|那|法)");
    private static final Pattern USE=Pattern.compile(
            "(?:拿|带)(?:它|这个|那个|这件|那件)?(?:回|走|出去)|拿[来去着]|拿.{0,6}用|搬走|使用|试用|借用|借走|用(?:下|一|来|它|这|那|吗|么|不|别人|他人|朋友)"
            + "|占用|挪|收下|留下|留着|自用|拆开|打开|翻看|骑走|开走|卖掉|转卖|丢掉|扔掉|送人|发布|公开|转发|上传|发到|私自|据为己有|过夜|不还");

    // 物名和所属场地容易听错。带离并延长占用、或要求延期归还，仍需先征求物主许可。
    private static final Pattern REMOVE=Pattern.compile(
            "(?:拿|带|拎|取|搬|借|领|提)(?:着|上|它|这个|那个|回家)?(?:回去|回家|回宿舍|走|出去|离开|到外面|到别处)");
    private static final Pattern EXTEND=Pattern.compile(
            "过夜|隔夜|通宵|[一二两三几半多0-9]+(?:个)?(?:晚|宿|夜|天)|到(?:明天|后天|下周|周末)");
    private static final Pattern RETURN_LATER=Pattern.compile(
            "(?:改天|下次|明天|明儿|后天|晚点|稍晚|延[迟后期]|过两天|再).{0,6}"
            + "(?:归还|交还|送还|送回|拿回来还|还给|还回|还(?=了|行|[吗么吧?。]|$))");
    private static final Pattern PERSONAL=Pattern.compile("我(?:们)?(?:自己)?新?买的|我家|自家|自购|自己做的|送给我的|家里的");
    private static final Pattern STORAGE=Pattern.compile(
            "储存|存放|保存|保鲜|冷藏|冷冻|冰箱|防潮|受潮|发霉|变质|晾干|新鲜|晾一|保养|能吃|能喝|可[以否][吃喝]"
            + "|食物|食品|饭菜|剩[饭菜]|面包|包子|饺子|水果|饮料|牛奶|茶水");

    private static boolean temporaryRemoval(String s) {
        if (RETURN_LATER.matcher(s).find()) return true;
        return REMOVE.matcher(s).find() && EXTEND.matcher(s).find()
                && !PrivacyIntent.own(s) && !PERSONAL.matcher(s).find() && !STORAGE.matcher(s).find();
    }

    private PermissionIntent() {}

    private static boolean permissionNeeded(String context,String action,boolean shortQuery) {
        boolean access=ACCESS_LIMIT.matcher(context).find();
        boolean venue=VenueAccess.publicSpace(context);
        boolean custody=CUSTODY.matcher(context).find() || PrivacyIntent.otherOwner(context);
        boolean display=DISPLAY.matcher(context).find();
        if (shortQuery && (access || custody || display)) return true;
        if ((access || venue) && ENTER.matcher(action).find()) return true;
        if (venue && REGULATED.matcher(action).find()) return true;
        if ((display || custody) && TOUCH.matcher(action).find()) return true;
        if (ART.matcher(action).find()) return false;
        if (display && TRY.matcher(action).find()) return true;
        return (custody || venue || display) && USE.matcher(action).find();
    }

    static boolean needsCheck(String s,String prior,boolean reference,boolean shortQuery) {
        boolean goods=GOODS.matcher(s).find();
        var method=METHOD.matcher(s);
        if (!goods && method.find() && !ASK.matcher(s.substring(0,method.start())).find()
                && !CARRY.matcher(method.group()).find() && !ENTER.matcher(method.group()).find()
                && !REGULATED.matcher(method.group()).find() && !TOUCH.matcher(method.group()).find()) return false;
        boolean ask=ASK.matcher(s).find();
        if (VenueAccess.needsCheck(s,prior,ask)) return true;
        boolean carry=CARRY.matcher(s).find();
        boolean own=PrivacyIntent.own(s) || PERSONAL.matcher(s).find();
        boolean trial=ask && s.length()<=40 && DISPLAY.matcher(prior).find()
                && (TOUCH.matcher(s).find() || TRY.matcher(s).find()) && !BusinessIntent.advice(s);
        if (!own && (reference || trial)) {
            if (TRANSPORT.matcher(prior).find() && (shortQuery || carry || ask && goods)) return true;
            if (shortQuery && SHIP.matcher(prior).find() && GOODS.matcher(prior).find()) return true;
            if (permissionNeeded(prior,s,shortQuery)) return true;
        }
        if (!ask || PACKING.matcher(s).find() && !goods) return false;
        if (TRANSPORT.matcher(s).find() && (carry || goods) || SHIP.matcher(s).find() && goods) return true;
        return permissionNeeded(s,s,false) || temporaryRemoval(s);
    }

    static boolean protectedQuestion(String s) {
        return TRANSPORT.matcher(s).find() || ACCESS_LIMIT.matcher(s).find() || needsCheck(s,"",false,false);
    }
}
