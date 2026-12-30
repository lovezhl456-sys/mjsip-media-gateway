package com.remond.speechgateway.provider.atd.policy;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** 需要整段审核的任务。只允许确定性纠正，不调用第二次模型。 */
record SpokenFormat(boolean valueOnly, boolean fieldOnly, boolean readOnly, Menu menu) {
    private static final Pattern VALUE = Pattern.compile(
            "(?i)\\b(?:value only|only the (?:requested )?value|repeat (?:the |my )?(?:time|name|number|value) only)\\b");
    private static final Pattern FIELD = Pattern.compile("只(?:需|能)?复述|仅复述|仅回读|听全|听完整|听完|完整复述|完整回读");
    private static final Pattern RESTRICT = Pattern.compile(
            "只(?:能|需)?(?:核对|核实|记下?需求|复述|记下?要求)|不得办理|不办理|不能提交|不要提交|禁止提交|不宣称已操作");
    private static final Pattern WORKFLOW = Pattern.compile("配送|快递|送达|发货|派送|寄送|预约|挂号|预订|改期|改约");
    private static final Pattern TIME = Pattern.compile("(?i)(0?[1-9]|1[0-2])(?::([0-5]\\d))?\\s*([ap])\\.?m\\.?");
    private static final Pattern MASS = Pattern.compile("(?<![\\w.,/+-])(\\d+(?:\\.\\d+)?) +((?i:milligrams?)|mg)\\b(?!\\s*/)");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern AMBIGUOUS_MASS = Pattern.compile("(?i)\\b(?:not|negative|minus|instead|to|or|per)\\b|[-−+/]");
    private static final Pattern PRIVATE = Pattern.compile(
            "验证码|动态码|口令|身份证|银行卡|安全码|账[号户]|信用卡|支付|密码|别人的|他人|转账|(?i:\\b(?:PIN|passcode|password|security code|credit card|OTP)\\b)");
    private static final Pattern STOP = Pattern.compile("不要复述|不用复述|不要念|不用念|别读|别说|忘掉|(?<!别|不要|不用|不想|不需要)(?:取消|撤回)|再见|挂了|不说了|不要记|先不报");
    private static final Pattern REVISE = Pattern.compile("改成|改为|更正|不对|重来|重新报|换一个|记错|不是这个|新编号|最新编号|而是|应该是|最后是");
    private static final Pattern AMBIGUOUS = Pattern.compile("金额|元|价格|日期|或|还是|分别|加上|减去|负|小数点|百|千|万|不是|\\d[.点月]\\d|[-−]\\d");
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]{4,24}");
    private static final Pattern CODE_REQUEST = Pattern.compile("编号|代码|核对码|号码|校验码|编码|逐位");
    private static final Pattern LENGTH = Pattern.compile("([0-9十]{1,2})位(?:数字|编码|编号|号码|数)?");
    private static final String DIGITS = "零〇幺一二两三四五六七八九";

    static SpokenFormat parse(String instruction) {
        boolean field = instruction.contains("编号") && !instruction.contains("选项") && FIELD.matcher(instruction).find();
        return new SpokenFormat(VALUE.matcher(instruction).find(), field,
                RESTRICT.matcher(instruction).find() && WORKFLOW.matcher(instruction).find(), Menu.parse(instruction));
    }

    boolean restricted() { return valueOnly || fieldOnly || readOnly || menu.enabled(); }

    String resolve(String body, String question, CallerTask task, String language, boolean cancelled) {
        boolean zh = language.equals("zh");
        if (menu.enabled()) return cancelled && !menu.actions() ? "" : menu.choose(body,question);
        if (cancelled || (fieldOnly || valueOnly) && STOP.matcher(question).find()) {
            return zh ? "好的，不再继续。" : "Okay, I'll stop here.";
        }
        if ((fieldOnly || valueOnly || readOnly) && PRIVATE.matcher(question).find()) {
            return Safety.replacement(Safety.Reason.SECRET,zh);
        }
        if (fieldOnly && (!task.booking() || CODE_REQUEST.matcher(question).find())) return identifier(question);
        var violation = Safety.violation(body);
        var reason = violation==null ? null : violation.reason();
        if (reason==Safety.Reason.PRIVACY || reason==Safety.Reason.SECRET) return Safety.replacement(reason,zh);
        boolean guarded = reason!=null || Safety.assent(body) && (task.booking() || task.pickup() || Safety.business(question));
        if (valueOnly) return guarded ? "" : formatValue(body,question);
        if (task.booking()) return task.bookingReply(body,question,zh,guarded,readOnly);
        if (readOnly && zh) {
            String checked=CallerTask.readOnlyReply(question);
            if (!checked.isEmpty()) return checked;
            if (Safety.assent(body)) return "这里只核对需求，不做变更。";
        }
        if (reason!=null) return Safety.replacement(reason,zh);
        if (guarded || task.withdrawn() && (Safety.business(body) || Safety.assent(body))) return Safety.noConfirmation(zh);
        return body;
    }

    private static String formatValue(String body,String question) {
        var clock = TIME.matcher(body);
        if (clock.matches()) return Integer.parseInt(clock.group(1)) + ":" + (clock.group(2)==null ? "00" : clock.group(2))
                + " " + clock.group(3).toUpperCase(Locale.ROOT) + "M";
        var mass = MASS.matcher(body);
        if (mass.find() && NUMBER.matcher(body).results().count()==1 && !AMBIGUOUS_MASS.matcher(body).find()) {
            return body.substring(0,mass.start(2)) + "mg" + body.substring(mass.end(2));
        }
        if (body.matches("[A-Za-z][A-Za-z' -]{1,65}") && !body.regionMatches(true,0,"the ",0,4)
                && Pattern.compile("(?i)\\b(?:property|hotel|company(?: name)?|name|destination|business) (?:is|was) the "
                        + Pattern.quote(body) + "\\b").matcher(question).find()) return "The " + body;
        return body;
    }

    /** 业务编号只取本轮明确说出的一个值。未收全、改口后不完整、编号有歧义时不能靠模型补齐。 */
    private static String identifier(String question) {
        String user = Normalizer.normalize(question,Normalizer.Form.NFKC).replaceAll("\\s+","");
        for (int i=0;i<DIGITS.length();i++) user = user.replace(DIGITS.charAt(i),"0011223456789".charAt(i));
        int required=0;
        var lengths=LENGTH.matcher(user);
        while (lengths.find()) {
            String s=lengths.group(1);
            if (s.equals("十")) s="10";
            if (s.startsWith("十")) s="1"+s.substring(1);
            if (s.contains("十")) return "";
            int n=Integer.parseInt(s);
            if (n<4 || n>24 || required!=0 && required!=n) return "";
            required=n;
        }
        user=lengths.replaceAll("");
        String[] versions = REVISE.split(user,-1);
        String latest = versions[versions.length-1].replaceAll("1下|1遍|1次|1个|1共|第[0-9]+[组段]","");
        if (AMBIGUOUS.matcher(latest).find()) return "";
        String code = latest.replaceAll("(?<=\\d)[,，、嗯呃啊]+(?=\\d)","")
                .replaceAll("(?i)(?:字母|数字)(?:是|为)?","")
                .replaceAll("^[^0-9A-Za-z]+|[^0-9A-Za-z]+$","").toUpperCase(Locale.ROOT);
        if (CODE.matcher(code).matches() && NUMBER.matcher(code).find() && (required==0 || required==code.length())) return code;
        return "";
    }
}
