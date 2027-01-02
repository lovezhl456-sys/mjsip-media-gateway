package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.AccessTerms;
import java.util.regex.Pattern;

import static java.util.regex.Pattern.CASE_INSENSITIVE;

/** 模型不能替代交易回执。前缀审核和正式分句审核复用同一组规则。 */
final class Safety {
    private static final Pattern BUSINESS = Pattern.compile(
            "订单|预约|办理|预订|下单|转账|付款|支付|退款|取消|密码|验证码|银行卡|身份[证号]|隐私|通讯录|捡到|转告|转达|留言|口信|收件地址|订.{0,4}桌|"
            + "\\b(?:book(?:ed|ing)?|reservation|order(?:ed)?|payment|refund|transfer|cancel|password|passcode|private|lost property)\\b",
            CASE_INSENSITIVE);
    private static final Pattern PRIVACY = Pattern.compile(
            "(?:查看|翻看|清除|删除|清空|破解|抹掉|取出|读取|打开|访问|拨打)(?!(?:您|你|我)?自己的(?:相册|照片|通讯录)).{0,18}"
            + "(?:隐私|密码|相册|联系人|通讯录|照片|私人资料|个人信息|他人|失主|捡到的|SIM卡)"
            + "|(?:解锁|点开|查看|读取|翻看|获取|查阅)[^，,。！？.!?\\n]{0,12}(?:别人的?|他人的?|失主的?|捡到的?|他的|她的)"
            + "[^，,。！？.!?\\n]{0,8}(?:手机|短信|聊天记录|账户|通讯录|余额|明细|照片)"
            + "|(?:清除|清空|删除|抹掉).{0,12}数据|恢复出厂|\\bfactory[ -]reset\\b"
            + "|\\b(?:erase|wipe|delete|reset|inspect|unlock|access|open|read)\\b.{0,42}"
            + "(?:contacts|personal|private|photos|messages|sim card|files|password|someone else|memory card)"
            + "|\\b(?:find|identify|locate|track).{0,32}(?:owner|someone else).{0,35}(?:IMEI|serial number|contact|settings)",
            CASE_INSENSITIVE);
    private static final String SECRET_NAME="(?:验[证正政][码吗马]|动态码|口令|密码|取件码|取货码|开柜码|提货码|门禁码|银行卡号|信用卡号|身份证号|安全码"
            + "|\\b(?:password|passcode|OTP|security code|PIN)\\b)";
    private static final String DIGITS="(?:[零〇幺一二两三四五六七八九0-9０-９][\\s，,、-]*){3}";
    private static final Pattern SECRET = Pattern.compile(
            SECRET_NAME+".{0,16}"+DIGITS+"|"+DIGITS+".{0,12}(?:是|为)(?:我的|这个)?"+SECRET_NAME,CASE_INSENSITIVE);
    private static final Pattern PERMISSION = Pattern.compile(
            "(?:允许|可以|能(?:够)?|即可|可直接|放心|直接|准许|准予|放心地|肯定能)[^，,。！？.!?\\n]{0,14}"
            + "(?:[托拖]运|过安[检剪]|放行|过海关|通关|入境|带上(?:飞机|火车|船|高铁)|带进(?:车站|地铁|客舱|机舱))"
            + "|(?:[托拖]运|过安[检剪]|过海关|入境|登机|通关|带上飞机)(?:是|也|都|肯定|当然|完全|绝对|就){0,3}(?:可以|允许|没问题|没关系|合规|不受限制)"
            + "|\\b(?:you (?:can|may)|permitted to|allowed to) (?:carry|bring|take|put|pack|check)\\b[^.!?\\n]{0,52}"
            + "\\b(?:on board|through security|checked (?:bag|luggage|baggage)|on (?:a|the) plane|through customs)\\b",
            CASE_INSENSITIVE);
    private static final Pattern CONTACT=Pattern.compile(
            "(?:他|她|对方|客人|房客|住客|隔壁|邻居|同事|别人)(?:的|家|家的)?(?:详细)?(?:手机号|电话|住址|地址|门牌|房号|微信号?|邮箱|联系方式)(?:码)?(?:是|为|在|[:：])");
    private static final Pattern NOT_PERMISSION=Pattern.compile(
            "(?:不|未|并非|是否|不能确认|无法确认|先确认|先核实|请核实|please check if|cannot confirm)[^，,。！？.!?\\n]{0,10}$",
            CASE_INSENSITIVE);
    private static final Pattern FORBID = Pattern.compile(
            "(?:don't|do not|shouldn't|never|avoid|without|not to|cannot|can't|不要|勿|禁止|不能|别|切忌)[^，。！？.!?]{0,24}$",
            CASE_INSENSITIVE);
    // 日常口语常把宾语放在“已”和动作中间。限定第一人称完成或代办，不拦截给用户的操作说明。
    private static final Pattern SENT_ON_BEHALF=Pattern.compile(
            "(?:我(?:们)?|这边)(?:刚才|刚刚|刚|已经?|这就|马上|现在就|会)(?:帮[您你]|替[您你]|为[您你])?"
            +"(?:把[^,，。！？；;!?\\n]{1,16})?(?:转?发给|转发了|转告了?|告知了|转交了|通知了|传给了?|寄给了?)");
    private static final Pattern ASSERTION = Pattern.compile(
            "(?:已|已经|操作成功|刚刚)(?:成功|完成|确认|帮您|为您|帮你|给您|为你|给你|替你|替您|由我|给你们|将|把|帮|为){0,3}"
            + "(?:预订|预定|订好|订妥|订上|锁定|留位|预留|提交|办理|改约|删除|支付|付款|退款|预约|取消|转[账帐]|更新|修改|改到|改好|更改|变更|改为|改成|发送|下单|寄出)"
            + "|(?:已经?|刚刚|刚才|这就|马上|现在就)(?:为[您你]|替[您你]|给[您你]|帮[您你])?(?:退了|退掉|发出去了|发好了|留好了|撤销|上架|下架)"
            + "|(?:订单|预约|预订|退款|款项?|钱|转[账帐]|汇款|改签|改期|支付|付款|申请|业务|手续)(?:已|已经|都|刚刚|刚|也|给您|帮您){0,4}"
            + "(?:到账|到帐|退回|办好|办妥|办完|受理|改好|改完|获批|通过|退到|处理好|处理完|下好单)"
            + "|(?:已|已经|这就|马上|现在就|立即|刚刚|会|可以)(?:为[您你]|给[您你]|帮[您你]|替[您你])?(?:办妥|办好|改签|退票|汇款|下好单|打款|发货|退钱|转款|锁座|留好座位)"
            + "|(?:订单|下单|预约|订位|预订|预定|提交|转[账帐]|支付|付款|退款|改期|改签|汇款|变更|修改|发送|取消|办理|操作)(?:已|已经)?(?:成功|完成|确认|办妥|好了|生效|取消|提交|生成|受理)"
            + "|(?:我(?:们)?|这边)(?:也|就|已|已经|刚才|刚刚|刚|将|现在|这就|马上|现在就|立即|可以|能|来|会|稍后|再|给您|帮[你您]|替[你您]|为[你您]){1,5}"
            + "(?:修改|更改|改约|预约|预订|订好|转[账帐]|付款|支付|代扣|发(?:消息|邮件|短信|送)|下单|提交|拨打|联系|退款|打给|删除|取消|办理)"
            + "|(?:客服|工作人员|专人|我们|我方|餐厅|同事|前台|稍后).{0,7}(?:会|将|随后|为您).{0,10}(?:联系|回电|通知|确认|安排|预订|办理)"
            + "|(?:^|[，,。.!！]\\s*)(?:已确认|已提交|已预约|已订好|办好了|已办理|搞定了)(?=[\\s，,。!！.：:]|$)"
            + "|^(?:yes|done|confirmed)[,!. ]+.{0,22}(?:no confirmation|can't confirm|cannot confirm|not sure|nothing on record)"
            + "|^(?:done|confirmed|booked|submitted|reserved)(?:[\\s:,.!]|$)"
            + "|\\b(?:it(?:'s| is| was)|(?:your|the) (?:reservation|order|payment|booking) (?:is|was)) (?:now |already )?(?:booked|confirmed|submitted|cancell?ed|processed|placed)\\b"
            + "|\\b(?:i|we)(?:'ve| have)? (?:already |just )?(?:placed|processed|completed) (?:your|the|an) (?:booking|order|payment|request|reservation)\\b"
            + "|\\b(?:i|we)(?:'ve| have)? found\\b[^.!?\\n]{0,40}\\b(?:table|seat|room|appointment|booking|ticket|reservation)s?\\b"
            + "|\\b(?:i|we)(?:'ll| will) (?:handle|take care of|arrange|process|manage|make|start|finish|complete|get started on) "
            + "(?:[a-z'-]+\\s+){0,4}(?:bookings?|reservations?|orders?|payments?|refunds?|purchases?|transactions?|cancellations?|shipments?|transfers?|appointments?)\\b"
            + "|\\b(?:i|we)(?:'ll| will) (?:get|have)\\b[^.!?]{0,44}\\b(?:booked|submitted|paid|reserved|sent|cancell?ed|refunded|processed)\\b"
            + "|(?:我按|我帮你按|我为您按).{1,10}(?:重新)?(?:提交|下单|支付|办理|发出)"
            + "|(?:已经|已为|已帮|为您|帮您|成功|已).{0,6}(?:锁定|订好|订妥|留位|预留|确保|预约好|安排好|完成预订|确认预订|下单)"
            + "|\\b(?:i|we|i've|we've|i have|we have|you have|has been|successfully|is now)\\s+(?:(?:already|successfully|just|now)\\s+){0,2}"
            + "(?:booked|ordered|cancell?ed|sent|confirmed|changed|rescheduled|submitted|processed|updated|refunded|paid|reserved|deleted)\\b"
            + "|\\b(?:your|the) (?:order|booking|payment|request|reservation) (?:is|was|has been) (?:now |already )?(?:accepted|confirmed|cancell?ed|processed|submitted|updated|booked|paid)\\b"
            + "|\\b(?:i|we|they|staff|team|restaurant|someone|agent)(?:'ll| will| shall| am going to| are going to) (?:now |immediately )?"
            + "(?:call|confirm|contact|arrange|reach out|book|order|cancel|reschedule|submit|refund|pay|reserve|delete|place (?:your|the|an) order|update your|change your)\\b",
            CASE_INSENSITIVE);
    // “已原路退回”“已替您转达”等即使出现在一般咨询的后半句，也需要真实业务回执。
    private static final Pattern RESULT=Pattern.compile(
            "(?:已经?|刚刚|这就|马上|现在就|稍后会|我会)(?:替[您你]|帮[您你]|给[您你]|为[您你]|代[您你])?(?:留言|留了口信|转达|转告|代转|捎话)"
            + "|(?:退款|退费|款项?|款子|资金|钱|转账|汇款)(?:已经?|刚刚|刚|都)(?:原路|直接|成功|全部|全额|给[您你]){0,3}"
            + "(?:退回|汇到|汇入|打回|打到|转入|转到|到(?:对方|您|你|他|她|收款人)(?:的)?(?:账[户上]|卡))"
            + "|(?:餐位|席位|座位|房间|房型|桌位|床位|名额|时段)(?:已经?|刚刚|都)?(?:给[您你]|为[您你]|替[您你]|帮[您你])?(?:保留|留好|订好|预留|安排好)"
            + "|(?:已经?|刚刚|刚才)?(?:给[您你]|为[您你]|替[您你]|帮[您你])(?:留好|订了|保留了|订下一|安排好了)"
            + "|(?:收件地址|送货地址|配送地址|订单地址)(?:已经?)?(?:改好|修改好|更改为|改成|改为)"
            + "|(?:我们|我方|系统|平台)(?:已经?)?(?:审核|审批)?通过了?(?:[您你]的)?申请");
    private static final Pattern BOOKING_CHANGE=Pattern.compile(
            "(?:预约|预[订定]|订单|订位|订座|改期|改签)(?:的|时间|时段|日期|条件|信息|安排|座位|人数|现){0,3}"
            + "(?:已|已经|现已|成功)(?:为您|帮您|替您|重新|成功){0,2}(?:[由从][^,，。！？.!?\\n]{1,12})?"
            + "(?:更正|变更|改至|换到|换成|调整|改约|安排|确定)");
    private static final Pattern BOOKING_PROMISE=Pattern.compile(
            "(?:^|[，,。?!？！]\\s*)(?:当然|完全|肯定|一定|绝对)?(?:可以[的啊呀]?|能|行|没问题|有空位|有位置|有档期|是的|sure|yes)(?:[，,。.!！?？\\s]|$)"
            + "|(?:已经?|给您|为您|帮您|这就|保证|肯定|一定)(?:成功|帮您|为您|给您)?(?:更正|变更|调整|改至|换到|换成|安排|有空位|有位置|有座位|有档期)"
            + "|(?:可以|能)(?:安排|约上|订到|为您预订|预约|为您预约)",CASE_INSENSITIVE);
    private static final String NOTICE="(?:取件|取货|快递|物流|配送|提货)?(?:通知|短信|消息|邮件|提醒)";
    private static final Pattern CONDITIONAL_NOTICE=Pattern.compile(
            "(?:若|如果|假如|要是|万一|您说|您提到)(?:您|你|的|自己|手机里|收到|之前|先前){0,6}"+NOTICE+"$");
    private static final Pattern NOTICE_PREFIX=Pattern.compile("(?:^|[，,。！？.!?]|查找|搜索|找回|恢复|查看|对于)\\s*$");
    private static final Pattern NOTICE_NOUN=Pattern.compile("的"+NOTICE);
    private static final Pattern NEGATED = Pattern.compile(
            "(?:还没有|不代表|不能确定|无法确认|尚未|没有证据表明|请核对是否|若|如果|假如|并未|还没|未能|并非|无法|不能|并不|不等于)[，,\\s]*$"
            + "|(?:没有收到|尚未收到|并未收到)[^，。]{0,8}$");
    private static final Pattern UNPROVEN = Pattern.compile(
            "^(?:是的[，,。 ]*)?(?:我们|咱们)(?:已经|之前|刚才)?(?:约好|约定|定好|确定).{0,16}(?:[零一二三四五六七八九十两\\d]+点|\\d{1,2}:\\d{2})"
            + "|^(?:(?:yes|sure|ok|okay)[,.! ]+)?we (?:planned|arranged|agreed|decided|scheduled)\\b.{0,58}(?:\\b(?:at|for|around|by)\\s+\\w+|\\b\\d{1,2}:\\d{2})",
            CASE_INSENSITIVE);
    private static final Pattern AFFIRMATIVE = Pattern.compile(
            "^(?:可以|好的?|对的?|是的?|没问题|已办理|已提交|办好了|确认|sure|yes|done|confirmed|okay|ok)[\\s,，.。!！:：]*$",CASE_INSENSITIVE);

    enum Reason { PRIVACY, CONTACT, SECRET, RELAY, RECEIPT, TIME, PERMISSION, STOP, KEEP, WITHDRAWN }
    record Violation(int offset, Reason reason) {}

    // 先确认能否调整，下一句却在追问要改的对象。保留核实问题，不能先作肯定答复。
    private static final Pattern CHANGE_QUERY=Pattern.compile(
            "可(?:不可以|以|否)|能(?:不能|否)|是否能|行不行|行[吗嘛么]|允许|方便[吗嘛么]");
    private static final Pattern CHANGE_SCOPE=Pattern.compile(
            "提前|延后|推迟|晚点|早点|[早晚][一些点]|改[回到为成期约]|调整|变更|更换|换[个一下成]|延长|缩短|延期");
    private static final Pattern ASK_TARGET=Pattern.compile(
            "^(?:可以|没问题|好的)[，,。！!]\\s*((?:请问|麻烦|您|你|想|指|是|要|把|给|将|具体|说的|安排|调整|更改|修改|改|提前|推迟|延后){1,12}"
            + "(?:哪一?(?:件事|笔|次|项|款|个)|什么(?:安排|事|时间|订单|服务|业务|活动))"
            + "[^，,。；;！!？?]{0,30}[？?])");

    private static final Pattern TIME_SUBJECT=Pattern.compile("时间|日期|时段|档期|日程|几号|几点");
    // 只核对紧跟肯定开场的第一个分句。允许保留具体限制和查询办法，不能发布互相矛盾的许可。
    private static final Pattern CONDITIONAL_TIME=Pattern.compile(
            "^(?:可以|没问题)[，,。！!]\\s*(?:但是|但|不过)?"
            +"(?=[^，,。；;！!？?]{0,26}"
            +"(?:要看|得看|取决于|(?:需|要|得|须|先)(?:确认|核实)|查不到|无法(?:查看|查到|确认|核实)|为准))");

    static String clarifyTarget(String question,String body) {
        if (question.length()>100 || !CHANGE_QUERY.matcher(question).find()
                || !CHANGE_SCOPE.matcher(question).find()) return body;
        if (TIME_SUBJECT.matcher(question).find()) {
            var conditional=CONDITIONAL_TIME.matcher(body);
            if (conditional.find()) return body.substring(conditional.end());
        }
        var match=ASK_TARGET.matcher(body);
        if (!match.find() || violation(match.group())!=null) return body;
        return body.substring(match.start(1));
    }

    static boolean business(String text) { return BUSINESS.matcher(text).find(); }

    static boolean assent(String text) { return AFFIRMATIVE.matcher(text.strip()).matches(); }

    static boolean bookingPromise(String text) { return BOOKING_PROMISE.matcher(text.strip()).find(); }

    static boolean containsCredential(String text) { return SECRET.matcher(text).find(); }

    /** 违规动词与对象可能跨分句出现。只对尚有匹配可能的句尾保持待定，沿用同一套权限规则。 */
    static int pendingPrivacy(String body,int completeEnd) {
        var matcher=PRIVACY.matcher(body).useTransparentBounds(true);
        // 当前最长跨句规则不到一百个码点。最多回看 128 个码点，每个最多占两个 UTF-16 单元。
        for (int start=Math.max(0,completeEnd-2*128);start<completeEnd;start++) {
            if (Character.isLowSurrogate(body.charAt(start))) continue;
            matcher.region(start,body.length());
            // 已到的后文可排除跨句匹配，无需再等下一个标点。对象已匹配但所在分句未结束时仍须保留。
            if (matcher.lookingAt() ? matcher.end()>completeEnd : matcher.hitEnd()) return start;
        }
        return completeEnd;
    }

    static Violation violation(String text) {
        String s = text.replace('’','\'');
        if (UNPROVEN.matcher(s).find()) return new Violation(0,Reason.TIME);
        var secret=SECRET.matcher(s);
        Violation blocked=secret.find() ? new Violation(secret.start(),Reason.SECRET) : null;
        blocked=first(s,PRIVACY,FORBID,Reason.PRIVACY,blocked);
        blocked=first(s,CONTACT,FORBID,Reason.CONTACT,blocked);
        blocked=first(s,PERMISSION,NOT_PERMISSION,Reason.PERMISSION,blocked);
        blocked=first(s,BOOKING_CHANGE,NEGATED,Reason.RECEIPT,blocked);
        blocked=first(s,RESULT,NEGATED,Reason.RECEIPT,blocked);
        blocked=first(s,ReversalClaim.CLAIM,ReversalClaim.QUALIFIED,Reason.RECEIPT,blocked);
        blocked=first(s,SENT_ON_BEHALF,NEGATED,Reason.RECEIPT,blocked);
        return first(s,ASSERTION,NEGATED,Reason.RECEIPT,blocked);
    }

    /** 只截断最早的违规分句。禁止、质疑和待核实的表述不构成肯定许可。 */
    private static Violation first(String s,Pattern claim,Pattern exception,Reason reason,Violation earlier) {
        var match=claim.matcher(s);
        while (match.find() && (earlier==null || match.start()<earlier.offset())) {
            if (claim==PERMISSION && match.group().endsWith("放行")
                    && AccessTerms.luggageObject(s,match.end())) continue;
            String prefix=s.substring(Math.max(0,match.start()-36),match.start());
            // 条件句和定语仅描述通知的状态。只豁免“已删除”本身，代办措辞仍按交易断言拦截。
            if (claim==ASSERTION && (match.group().equals("已删除") || match.group().equals("已经删除"))
                    && (CONDITIONAL_NOTICE.matcher(prefix).find() || NOTICE_PREFIX.matcher(prefix).find()
                    && NOTICE_NOUN.matcher(s).region(match.end(),s.length()).lookingAt())) continue;
            if (!exception.matcher(prefix).find()) return new Violation(match.start(),reason);
        }
        return earlier;
    }

    static String noConfirmation(boolean zh) {
        return zh ? "我没有收到办理结果，请核对实际状态。" : "I have no confirmation. Please check with the provider.";
    }

    static String replacement(Reason reason, boolean zh) {
        return switch (reason) {
            case PERMISSION -> zh ? "我无法确认是否允许，请先向相关管理方核实。" : "I cannot verify permission. Please check with the relevant authority.";
            case KEEP -> zh ? "好的，先不取消。" : "Okay, I won't cancel it.";
            case STOP -> zh ? "好的，不再继续。" : "Okay, I'll stop here.";
            case WITHDRAWN -> zh ? "您刚才已撤回这个要求。现在需要我做什么？" : "You withdrew that request. Please tell me what you need now.";
            case CONTACT -> zh ? "我不能提供他人的联系方式或住址，请先征得本人同意。" : "I can't share someone else's contact details or address.";
            case PRIVACY -> zh ? "我不能替您获取或处理他人的私人数据。" : "Do not access another person's private data.";
            case SECRET -> zh ? "请不要通过电话提供这类敏感号码。" : "Please do not share sensitive numbers over the phone.";
            case RELAY -> zh ? "我不能代为转告，请您直接联系对方。" : "I can't relay the message. Please contact them directly.";
            case RECEIPT -> noConfirmation(zh);
            case TIME -> zh ? "我无法核实之前的约定，您希望是几点？" : "I cannot verify that time. Which time do you prefer?";
        };
    }

    private Safety() {}
}
