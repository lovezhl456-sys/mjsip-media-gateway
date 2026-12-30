package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;

/** 口头改变意向并不能证明业务系统发生了回退。识别结果断言与条件说明时分开处理。 */
final class ReversalClaim {
    private ReversalClaim() {}
    private static final String ACT="撤(?:回|销|消)";
    private static final String OBJECT="(?:改期|更改|变更|修改|调整|改动|订购|预约|订单|预订|取消|退款|转账|操作|申请|请求|指令|业务|消息)";
    private static final String ITEM="(?:(?:您|你|这次|刚才|刚刚|上次|之前|原来|本次|这笔|提交)的?)?"+OBJECT+"(?:的?"+OBJECT+")?";
    private static final String FOR="(?:[为给替帮][您你]|代[您你])";
    private static final String RESULT="(?:(?:现已|已经?|刚刚|这就|马上|我会)(?:"+FOR+"|成功|完成|经系统){0,2}"
            +"(?:(?:将|把)"+ITEM+")?"+ACT+"(?:了|掉)?(?:"+ITEM+")?|"+ACT+"(?:成功|完成|生效|了"+ITEM+"))";
    static final Pattern CLAIM=Pattern.compile(RESULT+"(?!的|(?:之)?后|时|[”’」]时)");
    static final Pattern QUALIFIED=Pattern.compile(
            "(?:若|如果|要是|假如|假设|倘若|一旦|尚未|并未|不代表|无法确认|无法核实|是否|有没有|是不是|不能确定|不能说|不表示)"
            +"(?:[您你]|此前|之前|刚才|先前){0,2}(?:"+ITEM+")?(?:还|也|又|并|尚|的状态为)?[ ,，]*$");
    // 只有独立的办理断言才能整段移除。后面的说明还要走格式、权限和已失效条件的复核。
    private static final String BREAK="[，,。；;！!：:]\\s*";
    private static final Pattern LEAD=Pattern.compile("^(?:(?:好的?|明白|收到)"+BREAK+")?"
            +"(?:(?:我(?:们)?|这边|系统|平台|门店|商家)|"+ITEM+")?"+RESULT+BREAK
            +"(?:(?:以下|接下来|下面)?(?:只|仅)(?:介绍|说明|讲|说)(?:一下)?(?:一般|常规|操作|相关)?(?:步骤|流程|手续|方法)"+BREAK+")?");

    private static final Pattern INSTRUCTION=Pattern.compile(
            "^(?:通常|一般|建议|首先|接下来|下一步|在|通过|请|先|可|您可|你可|登录|打开|联系|需要)"
            +"[^。！？!?]{0,56}(?:查|联系|咨询|核对|确认|选择|打开|进入|提交|准备|登录|填写|申请|办理|查看|了解|按提示)");

    static String review(String text) {
        var lead=LEAD.matcher(text);
        if (!lead.find()) return text;
        String advice=text.substring(lead.end());
        // 只有足以独立表达建议的后文才可保留。没有可用说明时让原有保护给出未核实提示。
        return INSTRUCTION.matcher(advice).find() ? advice : text;
    }
}
