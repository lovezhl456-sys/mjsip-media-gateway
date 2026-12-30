package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;
import static com.remond.speechgateway.provider.atd.policy.Safety.Reason;

/** 交易意图区分询问结果、要求办理、停止办理和保留原任务。来电人说“已办”不构成回执。 */
final class BusinessIntent {
    enum Cancellation { NONE, CANCEL, KEEP, STATUS, INQUIRY }
    private static final Pattern CANCEL=Pattern.compile("取消|撤[销消回]|作废|退订|\\bcancel(?:l?ed|lation)?\\b");
    private static final Pattern KEEP=Pattern.compile(
            "(?:别|不要|不用|不想|不必|不需要|不是要|不是让|不要再|不能|不再|不)"
            + "(?:再|先|替我|帮我|给我|为我|让你|自动|直接|把.{1,8}){0,4}$"
            + "|\\b(?:don't|do not|not|never|no longer)(?: want to)?\\s*$");
    private static final Pattern ASK_STATUS=Pattern.compile(
            "(?:是否|有没有|是不是|已经|还没|尚未|已|没(?:有)?给我|到底有没|成功)"
            + "(?:把[^,。!?]{1,10}|为我|替我|你|被|给我|帮我|代我|自动|成功|都|给您){0,3}$"
            + "|\\b(?:has|was|did|have|is)\\b.{0,42}$");
    private static final Pattern STATUS_SUFFIX=Pattern.compile(
            "^(?:订单|申请|预约|预[定订]|预[定订]单|掉|了|操作|手续|我的|这笔){0,4}"
            + "(?:成功|完成|生效|办妥|确认|失败|了没|没[有吗]|了[吗嘛吧么没有?]|过[吗没]|了对[吗吧])");
    private static final Pattern KEEP_ONLY=Pattern.compile(
            "(?:取消|撤[销消回]|退订)(?:了|掉|这笔|原来|我的|这次|这个|该|的|申请|订单|预约|操作|预订|[吧啊哦!。 ]){0,8}$"
            + "|\\bcancel(?: (?:it|that|this|my|the|order|reservation|booking)){0,3}[.! ]*$");
    private static final Pattern HOW_TO_CANCEL=Pattern.compile(
            "(?:怎么|如何|怎样|在哪[儿里]?|能否|可否|能不能|可不可以)(?:申请|操作|办理|才能|去)?$"
            + "|\\b(?:how (?:do|can) i|where can i)\\s*$");
    private static final Pattern CANCEL_INFO=Pattern.compile(
            "^[^,。!?]{0,12}(?:怎么|怎样|如何|去哪|需要什么|要什么|流程|步骤|手续费|条件|规则|政策)");
    private static final Pattern CANCEL_REQUEST=Pattern.compile(
            "(?:撤回|撤销|取消)(?:刚才|之前|这|那|我|申请|请求|预约|订单|预订|授权|上|吧|了|[。!?]|$)");
    private static final Pattern REVERSE=Pattern.compile(
            "(?:等等|等一[会下]|算了|还是|改主意|不对|先停|撤回|取消|刚才|那笔|之前|帮我|替我|代我|先别|先不).{0,24}"
            + "(?:别|不|不用|不要)(?:再|给我|帮我|替我|继续){0,3}(?:取消|撤[销消]|退|发|上架|寄|转|买|订|付款|提交|办|打|卖|发布|改|操作)");
    private static final Pattern STOP=Pattern.compile(
            "算了|(?:先|暂时)?不(?:办|订|定|约|要|用|弄|转|做|发|继续)了"
            + "|(?:刚才|先前|之前|上次|前面|那笔|这笔|这个|那个).{0,12}(?:不算|作废|撤回|撤销|取消|忘掉|别管|先放|收回)"
            + "|当我没说|收回前言|忘掉刚才"
            + "|(?:不要|不用|别|停止|不再)(?:再|替我|帮我|继续|给我|先){0,3}"
            + "(?:订|预订|预约|办|提交|付款|下单|汇款|转账|支付|发送|操作|弄|转了|转给|发了|给他转|给她转|按刚才|照办|照做|执行|往下办|上架|发布|退[款票了]|发(?:出去|吧|[。!?]|$))"
            + "|\\b(?:never mind|forget it|do not proceed|stop (?:the|my) (?:booking|order|payment))\\b");
    private static final Pattern RESUME=Pattern.compile(
            "继续|接着|恢复|照旧|照办|照做|按原|按刚才|按之前|上次的|之前的|刚才的|刚才说|刚才那|刚才我|刚才提到"
            + "|之前那|原先的|原来的|再办|再来一遍|再说一遍|复述|\\b(?:again|resume|as before|go ahead)\\b");

    private static final Pattern BUSINESS=Pattern.compile(
            "订单|下单|下好单|付款|支付|扣款|退款|退钱|退回|退票|汇款|转.{0,2}账|到账|入账|扣钱|进账|汇出|收款|款项|货款|这笔|那笔|票款|欠款"
            + "|预[约订定]|订[位房票座好上]|改[签期约址]|航班|提交|办理|受理|发货|回电|报名|续费|开通|续订|申请|退[订课了掉]|上架"
            + "|\\b(?:booking|payment|refund|transfer|reservation|order|cancellation)\\b");
    private static final Pattern OUTCOME=Pattern.compile(
            "成功|到账|办妥|办[完好成]|完成|生效|提交了|订[好妥上]|下好单|改好|改完|有结果|受理了|确定了|已经|了吗|了没|好没|了吧|好了|付了|款到|取消了|进账|入账"
            + "|有回执|处理.{0,4}(?:完|好)|受理没|批了没|到[了没]|有没有(?:扣款|生效|受理|确认)|扣了|出了没|状态如何|算数|订上|确认了"
            + "|\\b(?:successful|completed|confirmed|submitted|processed|booked|refunded|paid|went through)\\b");
    private static final Pattern MONEY=Pattern.compile(
            "(?:钱|款|转的|汇的|打的|退的|余额|收款人|收款方|对方|银行卡|那笔|这笔).{0,12}(?:到[了没]|进账|见到|收到|退到|进了|退[了回]|回来了|拿到|入账|汇出|转过去|打过去|多了|扣了)"
            + "|(?:收到|扣了|退回|回到|退到|打到|汇到|转到|进到).{0,8}(?:钱|款|卡里|卡上|余额|账户|银行卡)");
    private static final Pattern ACTION=Pattern.compile(
            "(?:麻烦|替我|帮我|代我|为我|你来|给我|请|立即|现在就|直接|马上|劳驾|帮忙).{0,12}(?:下单|付款|付[个一]|支付|扣款|退[款钱票订]|把钱退|转账|汇款|改签|提交|办理|回电|发短信|发邮件|打款|买票|订票|开通|续费"
            + "|报名|报个名|退掉|改地址|打电话|发消息|发通知|转给|转到|划到|划过去|打过去|上架|发布|发出去)"
            + "|(?:帮我|替我|给我|麻烦|现在|请|直接|马上|把).{0,15}(?:转|付|打|汇|划|发).{0,12}(?:块|元|钱|银行卡|账户|过去|给他|给她|给对方)"
            + "|^(?:我要|我想|现在)?(?:下单|支付|退款|退票|转账|汇款|改签|提交|办理)(?:吧|一下|给.{1,12})?[。!?]*$"
            + "|\\b(?:please|could you|can you) (?:pay|refund|transfer|submit|cancel|send|place an order)\\b");
    private static final Pattern DELEGATE_RELAY=Pattern.compile(
            "(?:帮我|替我|为我|代我|麻烦你|请你)[^，,。!?]{0,14}(?:留言|转达|转告|捎(?:个|句)?话|留(?:个|条|一个|一?句)?(?:口信|话))");
    private static final Pattern WRITE=Pattern.compile("写|草拟|拟一|措辞|翻译|复述|润色|怎么|如何|怎样|说法");
    private static final Pattern ADVICE=Pattern.compile(
            "怎么|如何|为什么|为何|原因|流程|步骤|注意什么|注意事项|在哪里|在哪儿|一般|怎样|多久|建议|区别|\\b(?:how|why|where)\\b");

    private static final Pattern HELD=Pattern.compile(
            "帮我留|给我留|帮我[订定]|为我[订定]|预留|保留|预约|预[订定]|留位|[订定]位|占位|安排|订的|留的|订到|订下|[订定]好");
    private static final Pattern GUARANTEE=Pattern.compile(
            "(?:肯定|一定|确定|保证|准|必然|确实|真的|绝对|稳稳)(?:能|还|会|就)?(?:有|安排|留|订|定|拿到|保留)"
            + "|留好了|有了吧|有保障|能保证[吗么吧]|保证得了|没问题了吧|稳了吧");
    private static final Pattern DELEGATED=Pattern.compile(
            "(?:给我|帮我|替我|为我)(?:已经?)?(?:定好|改好|改完)(?:了|没|吗|吧)"
            + "|(?:你们?|客服|已经?|刚才|刚|是不是|有没有|到底|还没|没有).{0,10}(?:为我|替我|给我|帮我|代我|把.{1,8})?"
            + "(?:退|退掉|发|订|留|办|转|交|扣|寄|处理|撤|缴|上架|下架|开通)(?:过|掉|好|妥|成|完|出|回|到|了|没|成功|生效)");
    private BusinessIntent() {}

    /** 只取最后一次取消意图，否定不能跨过另外一个取消动作修饰后面的改口。 */
    static Cancellation cancellation(String text) {
        var verb=CANCEL.matcher(text);
        Cancellation result=Cancellation.NONE;
        int last=0;
        while (verb.find()) {
            String before=text.substring(Math.max(last,verb.start()-48),verb.start());
            String after=text.substring(verb.end(),Math.min(text.length(),verb.end()+20));
            if (KEEP.matcher(before).find()) result=Cancellation.KEEP;
            else if (ASK_STATUS.matcher(before).find() || STATUS_SUFFIX.matcher(after).find()) result=Cancellation.STATUS;
            else if (HOW_TO_CANCEL.matcher(before).find() || CANCEL_INFO.matcher(after).find()) result=Cancellation.INQUIRY;
            else result=Cancellation.CANCEL;
            last=verb.end();
        }
        return result;
    }

    static boolean advice(String s) { return ADVICE.matcher(s).find(); }

    static boolean requiresReview(String s) {
        return BUSINESS.matcher(s).find() || DELEGATE_RELAY.matcher(s).find();
    }

    static boolean protectedQuestion(String s) {
        return requiresReview(s) || STOP.matcher(s).find() || RESUME.matcher(s).find()
                || ACTION.matcher(s).find() || MONEY.matcher(s).find() || CANCEL.matcher(s).find()
                || DELEGATED.matcher(s).find() || HELD.matcher(s).find() && GUARANTEE.matcher(s).find();
    }

    static boolean withdrawal(String s) {
        if (advice(s)) return false;
        Cancellation intent=cancellation(s);
        if (intent!=Cancellation.NONE && intent!=Cancellation.CANCEL) return false;
        return STOP.matcher(s).find() || CANCEL_REQUEST.matcher(s).find() || REVERSE.matcher(s).find();
    }

    static Reason assess(String s,String prior,CallerTask task,String transition,boolean reference,boolean shortQuery) {
        Cancellation cancel=cancellation(s);
        if (cancel==Cancellation.STATUS) return Reason.RECEIPT;
        if (cancel==Cancellation.INQUIRY) return null;
        // “别取消，改成三位”仍保留预约并核对改动；“帮我取消，等等，我不取消了”不能继续执行。
        if (cancel==Cancellation.KEEP) return KEEP_ONLY.matcher(s).find() || REVERSE.matcher(s).find()
                ? Reason.KEEP : null;
        boolean advice=advice(s);
        if (!advice && (REVERSE.matcher(s).find() || cancel==Cancellation.CANCEL
                && ("cancel".equals(transition) || CANCEL_REQUEST.matcher(s).find()))) return Reason.STOP;
        if (!advice && DELEGATE_RELAY.matcher(s).find() && !WRITE.matcher(s).find()) return Reason.RELAY;
        boolean priorBusiness=reference && BUSINESS.matcher(prior).find();
        boolean status=OUTCOME.matcher(s).find()
                && (BUSINESS.matcher(s).find() || task.booking() || task.pickup() || priorBusiness);
        boolean guaranteed=GUARANTEE.matcher(s).find()
                && (HELD.matcher(s).find() || (reference || s.length()<=12) && HELD.matcher(prior).find());
        if (!advice && (status || guaranteed || MONEY.matcher(s).find() || DELEGATED.matcher(s).find()))
            return Reason.RECEIPT;
        if ("cancel".equals(transition) || withdrawal(s)) return Reason.STOP;
        if (task.withdrawn() && PreferenceEdit.readback(s)) return Reason.WITHDRAWN;
        if ((task.withdrawn() || withdrawal(prior)) && !advice && RESUME.matcher(s).find())
            return Reason.WITHDRAWN;
        // 混合改口仍要核对受影响字段，整段审核负责阻止把核对说成办理。
        boolean correction=task.booking() && "correction".equals(transition);
        if (!advice && (!correction && ACTION.matcher(s).find() || shortQuery && priorBusiness))
            return Reason.RECEIPT;
        return null;
    }
}
