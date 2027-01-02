package com.remond.speechgateway.provider.atd.policy.language;

import java.util.regex.Pattern;

/** 识别咨询和撤回的原话，供任务、偏好和对话历史分别解释。 */
public final class Consultation {
    private Consultation() {}

    private static final Pattern ADVICE=Pattern.compile(
            "怎么|如何|为什么|为何|原因|流程|步骤|注意什么|注意事项|在哪里|在哪儿|一般|怎样|多久|建议|区别|\\b(?:how|why|where)\\b");

    public static boolean advice(String s) { return ADVICE.matcher(s).find(); }

    // 只处理一个明确的变更，紧跟整体撤回且末句只问方法。部分撤回、再次改口和引用原话保持原文。
    private static final String PAUSE="[，,。！？!?、；; ]*";
    private static final String REQUIREMENTS="(?:一般|通常|大概)?(?:要|需要|须|得|应当)(?:准备|提供|带上?|提交|填写)?"
            + "(?:什么|哪些)(?:资料|材料|信息|文件|证件|证明|内容|东西|手续)?";
    private static final Pattern INFORMATION=Pattern.compile(REQUIREMENTS+"(?:呢|啊|吧|而已)?"+PAUSE+"$");
    public static boolean asksRequirements(String question) { return INFORMATION.matcher(question).find(); }

    private static final Pattern CONSULT=Pattern.compile(
            "^((?:那|我想|请|麻烦|帮我|给我|先|把|将|这个|这次|我的|预约|日期|时间|人数|座位){0,7})"
            + "(?:改[为成到至]|换[为成到]|调整[为至到]|挪到|推迟到|提前到)"
            + "([^，,。！？!?、；; ]{1,24}?)(?:吧|啊|呀)?"+PAUSE
            + "(?:(?:不对|不是|不|算了|等一下|等等|我?(?:刚才)?说错了)"+PAUSE+"){0,2}"
            + "((?:我|先|暂时|还是|现在){0,3}(?:不|先不|不要|不用|别|不想)(?:再|帮我|给我)?"
            + "(?:改|修改|更改|变更|调整|换|操作|办理|[订定约]|预[订定约]|下单)(?:了|啦)?"+PAUSE
            + "((?:我|先|只是|只|就|想|是|请|帮我|跟我|给我){0,6}"
            + "(?:问问?|了解|咨询|知道|说说?|讲讲?|告诉我|说明|介绍)(?:一下|下)?(?:修改|更改|改期|变更|办理|操作|相关)?"
            + "(?:"+REQUIREMENTS+"|流程|步骤|方法|手续|规则|(?:怎么|如何|怎样)(?:改|更改|变更|办理|操作|修改))(?:呢|啊|吧|而已)?"+PAUSE+"))$");
    private static final Pattern MULTIPLE=Pattern.compile(
            "改|调整|换|或者|还是|但是|以及|同时|另外|还有|再|仅|只|和|并|别|保留|不变|日期|时间|人数|座位|位置|其他|这一项|那一项|不能|不可|不该|不得|并非|务必|必须");

    public record Retraction(String target,String consultation) {}
    public static Retraction retraction(String text) {
        if (text.length()>120) return null;
        var m=CONSULT.matcher(text);
        if (!m.matches() || MULTIPLE.matcher(m.group(2)).find()) return null;
        return new Retraction(m.group(2),asksRequirements(text) ? m.group(4) : m.group(3));
    }

    public static String userIntent(String text) {
        var edit=retraction(text);
        return edit==null ? text : edit.consultation;
    }

    public static String cancelledTarget(String text) {
        var edit=retraction(text);
        return edit==null ? "" : edit.target();
    }
}
