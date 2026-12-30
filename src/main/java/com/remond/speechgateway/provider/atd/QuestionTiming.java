package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.regex.Pattern;

/** 首问准备和单拍确认共用保守的问句范围。不能由标点单独决定完整性。 */
record QuestionTiming(boolean firstQuestion, boolean measuredEnd, boolean dynamicEnd) {
    QuestionTiming(boolean firstQuestion,boolean measuredEnd) {
        this(firstQuestion,measuredEnd,measuredEnd && Boolean.getBoolean("mjsip.atd.dynamicEnd"));
    }
    QuestionTiming {
        dynamicEnd=dynamicEnd && measuredEnd;
    }
    static final QuestionTiming OFF = new QuestionTiming(false,false);
    private static final Pattern FIELD = Pattern.compile(
            "[\\p{N}零〇二三四五六七八九十两幺百千万亿壹贰叁肆伍陆柒捌玖]|(?<!收)拾|姓名|名字|姓氏|我叫|我姓|叫做|先生|小姐|女士|"
            + "住址|地址|门牌|路口|街道|小区|栋|单元|邮编|收件人|联系|身份证|证件|号码|手机号|邮箱|电话|"
            + "预定|预约|预订|订单|下单|金额|转账|提现|支付|退款|余额|验证码|密码|隐私|病历|处方|用药|剂量|就诊|手术");
    private static final Pattern PRIVATE=Pattern.compile(
            "家住|我住|住在|我家|寄往|送到|送往|收货|家庭|生日|找人|个人信息|个人资料|定位|微信|聊天记录|"
            + "通讯录|账号|账户|银行卡|短信|相册|解锁|名片|私信|"
            + "(?:查看|查找|翻看|访问|获取|读取|打开|破解|删除|恢复|导出).{0,12}(?:手机|照片|数据|记录|文件|信息|位置)|"
            + "(?:大道|大街|胡同|巷|路|街)(?:附近|怎么|如何|在哪|离|口|到)|"
            + "^(?:请问)?\\p{IsHan}{2,4}(?:今天|现在|明天)?(?:在哪儿?|住哪|去了哪|是谁|叫什么)");
    private static final Pattern PERMISSION=Pattern.compile(
            "允许|许可|合规|违规|准许|禁止|合法|违法|规定|让带|违禁|危险品|管制|刀具|枪支|锂电池|充电宝");
    // “第一次去旅行”和“想买一台电脑，怎么选”是经验咨询。序号、清单、报价、凭证和代办仍按字段处理。
    private static final Pattern ADVICE=Pattern.compile("怎么|如何|什么|哪种|哪些|怎样");
    private static final Pattern FIRST_EXPERIENCE=Pattern.compile(
            "^(?:我|孩子|今天|准备|打算){0,2}第一次(?:去|到|来|参加|学|练|做|养|爬|种|玩|使用|接触|露营|旅行|搬家)");
    private static final Pattern ARTICLE=Pattern.compile(
            "(?:选|买|挑|入手|摆|放|种|养|泡|冲|写|寄|看|穿|使用)了?一[台张把棵盆件套本双部盏款封杯个条只支辆幅]");
    private static final Pattern EXACT=Pattern.compile(
            "票|卡|券|凭|证|合同|单据|收据|账|办理|支付|付款|银行|转让|报价|多少|价钱|价格|费用|预算|钱|元|"
            + "几[个张台次位]|数量|份数|只要|只买|只选|仅|必须|总共|合计|帮我|替我|代我|给我买|我要买|请买|药|医院|看病|章|课时|场次");
    private static final Pattern GUARDED = Pattern.compile(
            "这个|那个|这样|那样|这件|那件|这次|那次|前者|后者|刚才|之前|上次|上面|原来|接着|继续|上述|前面|[他她它]|"
            + "不|没|(?<![特区分个类鉴])别|撤|取消|改[为到成]|换成|重新|更正|说错|等一下|等等|稍等|先停|"
            + "或许|可能|大概|好像|也许|似乎|记不清|[呃嗯唔]|…|\\.\\.");
    private static final Pattern QUESTION = Pattern.compile(
            "(?:怎么|如何|为何|为什么|哪些|哪个|什么|哪里|哪儿|哪种|多长|多久|多少|多远|怎样|还是).{0,22}$|吗$");
    private static final Pattern ADVICE_REQUEST=Pattern.compile(
            "(?:讲|说|说明|介绍|告诉我|教我|想知道|想了解)(?:讲|说|下|具体|清楚|应该|到底|要)?"
            + "(?:怎么|如何|怎样|哪种|哪些|哪个|什么)[\\p{IsHan}]{1,14}$");
    private static final Pattern REQUEST_GUARD=Pattern.compile("不|没|取消|撤|改|换成|要么|纠正|不是|假如|如果|办理|确认|密码|账号|[0-9]");
    private static final Pattern INCOMPLETE = Pattern.compile(
            "(?:怎么|如何|哪|还是|怎样的|为什么要|怎样才能|如果|因为|就是|比如|需要|应该|帮我|我想|我准备|"
            + "我打算|先|和|或者|但|要|的|在|到|把|给|是|从|再|去|向|想|用|有|带|买|做|能|可以)$");
    private static final Pattern UNSETTLED = Pattern.compile(
            "一|第|几[份次点个件天]|先别|改口|改下|算了|等等|抱歉|对不起|[唉啊哎额]|"
            + "以及|还有|接下来|然后|可是|但是|或者|的话$|能否$|先说$|怎么办才$");

    boolean enabled() { return firstQuestion || measuredEnd; }

    // 动态缩短等待时进一步排除数量词和可能补充、改口的表达，不改变普通起草资格。
    static boolean settledQuestion(String text) {
        return ordinary(text) && !UNSETTLED.matcher(TurnIntent.words(text)).find();
    }

    static boolean field(String text) {
        if (FIELD.matcher(text).find() || PRIVATE.matcher(text).find() || PERMISSION.matcher(text).find()) return true;
        int one=text.indexOf('一');
        if (one<0) return false;
        return one!=text.lastIndexOf('一') || !ADVICE.matcher(text).find() || EXACT.matcher(text).find()
                || !(FIRST_EXPERIENCE.matcher(text).find() || ARTICLE.matcher(text).find());
    }

    // 陈述标点下也可能有完整问法。只允许预备草稿，不授予提前确认句末的资格。
    static boolean instruction(String text) {
        if (text.isBlank() || text.length()>96 || !text.endsWith("。")
                || REQUEST_GUARD.matcher(text).find() || ReplyPolicy.protectedQuestion(text)) return false;
        int pause=text.replace(',','，').indexOf('，');
        String request=pause>0 && TurnIntent.of(text.substring(0,pause),true)==TurnIntent.PAUSE
                ? text.substring(pause+1):text;
        if (field(request)) return false;
        String clause=text.substring(Math.max(text.lastIndexOf('，'),text.lastIndexOf(','))+1).strip();
        return ADVICE_REQUEST.matcher(TurnIntent.words(clause)).find() && settledQuestion(clause);
    }

    private static final Pattern OPEN_ACTION=Pattern.compile(
            "(?:还得|还需|还要|应该|必须|需要|打算|想要|计划)$"
            + "|(?:准备|打算|想|计划|要)在[\\p{IsHan}]{1,9}(?:上|里|下|旁|边|前|后|内|外|附近)[\\p{IsHan}]$"
            + "|(?:需要|应该|打算|要|想|准备|还得)[带买做用找借拿选配装放]$");

    // eager 可能落在助动词或动作之后。保留本窗唯一的预取机会给续说，终稿提交不受影响。
    static boolean openAction(String text) {
        if (text.length()>96 || text.indexOf('？')>=0 || text.indexOf('?')>=0)return false;
        String words=TurnIntent.words(text);
        return words.length()>=5 && !QUESTION.matcher(words).find() && !words.endsWith("呢")
                && !REQUEST_GUARD.matcher(words).find()
                && OPEN_ACTION.matcher(words).find();
    }

    // 完整交流后的承接只服务于一般性咨询，报价、数量、代办等精确信息不使用此入口。
    static boolean ordinaryAdvice(String text) {
        String words=TurnIntent.words(text);
        return ordinary(text) && ADVICE.matcher(words).find() && !EXACT.matcher(words).find();
    }

    static boolean ordinary(String text) {
        if (text.length()>96 || !text.matches("[\\p{IsHan}\\s，,、。.!！?？]+")
                || text.matches(".*[，,、]\\s*[。.!！?？]*$")) return false;
        String words=TurnIntent.words(text);
        return words.length()>=5 && !field(words) && !GUARDED.matcher(words).find()
                && QUESTION.matcher(words).find() && !INCOMPLETE.matcher(words).find()
                && !TurnIntent.unfinished(text) && !MandarinTurnPolicy.unfinished(text)
                && !ReplyPolicy.protectedQuestion(text);
    }
}
