package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.Consultation;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.remond.speechgateway.provider.atd.policy.Safety.Reason;

/** 来电意图只决定能否答复，不把来电人的确认、模型历史或用量回执当成办理凭证。 */
final class ReplyAuthorization {
    private static final Pattern REFERENCE=Pattern.compile(
            "^(?:那|这|它|他|她|我能|我可以|我可否|刚才|之前|上次|照旧|还|继续|再|接着|就|按原|能|可以|算|成|好|行|办|成功|允许|到底|换成|换个|能否)"
            + "|\\b(?:it|that|this|those|the same|again|go ahead)\\b|(?:这个|那个|这一笔|刚才|按原来|照旧|那笔|它|里面|进去|随身|接着办|上一轮)");
    private static final Pattern SHORT_QUESTION=Pattern.compile(
            "^(?:那|这|现在|到底|还|就|算|也|真|这样|这个|那个|它|这么做|那样|这样做|换成.{1,8}|,){0,6}"
            + "(?:可以|允许|能|行|可不可以|能不能|行不行|好了|确定|成了|确认|成功|办妥|办完|办好|没问题|合规|放行|继续|照旧|算了|没事)?[吗嘛么吧呢了啊呀不 ,?。!]*$"
            + "|\\b(?:is it ok|is that allowed|can i|confirmed|done)\\b");

    private static final Pattern CLARIFICATION=Pattern.compile(
            "(?:不是问|不是想问|不问|不考虑|不讨论|不关心|不用说)[^,。!?]{1,46}[,。!?](?:只(?:想|要)?问|只想知道|我想问|我问的是|而是)?");
    private static final Pattern HAN_SPACE=Pattern.compile("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})");
    private static final Pattern CHECKED=Pattern.compile("[拖脱驮]运|托[孕韵]");
    private static final Pattern SECURITY=Pattern.compile("安[剪捡减简]");
    private static final Pattern CODE=Pattern.compile("验[正政]码|验证[吗马]");
    private static final Pattern LEAD=Pattern.compile("^(?:请问|嗯+|好的?|哦|对|那请问)[,。! ]*");

    private ReplyAuthorization() {}

    // 只在判定副本合并常见识别误字，原文、历史和已核对的字段均不改写。
    static String normalize(String text) {
        String s=Normalizer.normalize(text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace('’','\'').strip();
        s=HAN_SPACE.matcher(s).replaceAll("");
        s=CHECKED.matcher(s).replaceAll("托运");
        s=SECURITY.matcher(s).replaceAll("安检");
        return CODE.matcher(s).replaceAll("验证码").replace("转帐","转账").replace("到帐","到账").replace("帐户","账户");
    }

    /** 首问端点判定仍需排除依赖上文和有字段风险的短句，不从一次局部识别推导许可。 */
    static boolean protectedQuestion(String text) {
        String s=normalize(text);
        return Safety.business(s) || BusinessIntent.protectedQuestion(s)
                || PermissionIntent.protectedQuestion(s) || PrivacyIntent.protectedQuestion(s);
    }

    /** 投递前先对原文检查，再允许调用方给上文加追问提示。跨轮口令及回声不能借下一问发出。 */
    static List<Map<String,String>> modelHistory(List<Map<String,String>> history) {
        if (history.isEmpty()) return history;
        List<Map<String,String>> visible=new ArrayList<>(history.size());
        String previous="";
        boolean omit=false;
        int latest=0;
        for (var item:history) {
            String line=normalize(item.get("content"));
            if (item.get("role").equals("user")) {
                boolean stop=BusinessIntent.withdrawal(line);
                if (stop) visible.subList(latest,visible.size()).clear();
                latest=visible.size();
                omit=stop || PrivacyIntent.disclosed(previous,line);
                previous=line;
                if (!omit) visible.add(item);
            } else if (!omit && !PrivacyIntent.disclosed(previous,line)) visible.add(item);
        }
        return visible;
    }

    private static String lastCaller(List<Map<String,String>> history) {
        for (int i=history.size()-1;i>=0;i--) {
            if ("user".equals(history.get(i).get("role"))) return normalize(history.get(i).get("content"));
        }
        return "";
    }

    static Reason assess(String question,List<Map<String,String>> history,CallerTask task,String transition) {
        String prior=lastCaller(history);
        String s=LEAD.matcher(normalize(question)).replaceFirst("");
        if (PrivacyIntent.disclosed(prior,s)) return Reason.SECRET;
        s=CLARIFICATION.matcher(s).replaceFirst("");
        boolean advice=Consultation.advice(s);
        if ("switch".equals(transition)) prior="";
        boolean shortQuery=!advice && !s.isBlank() && s.length()<=40 && SHORT_QUESTION.matcher(s).find();
        boolean reference=!advice && s.length()<=80 && (shortQuery || REFERENCE.matcher(s).find());
        var privacy=PrivacyIntent.assess(s,prior,reference,shortQuery,advice);
        if (privacy!=null) return privacy;
        if (PermissionIntent.needsCheck(s,prior,reference,shortQuery)) return Reason.PERMISSION;
        return BusinessIntent.assess(s,prior,task,transition,reference,shortQuery);
    }
}
