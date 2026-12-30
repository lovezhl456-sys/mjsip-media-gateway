package com.remond.speechgateway.provider.atd.policy;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 电话短答只约束一般问答的组织方式，不裁剪正文，不修改用户的字数、格式和业务要求。 */
final class SpokenBrevity {
    private static final Pattern DETAILED = Pattern.compile(
            "步骤|详细|展开|完整|长篇|具体介绍|逐[条项一]|分别|列出|哪些|清单|所有|比较一下|举例|写一|故事|朗读"
            + "|[一二两三四五六七八九十0-9几多][个点步项种条部段句话]|[字词]以内|字以上|先.{0,24}再|同时"
            + "|(?i:in detail|step by step|comprehensive|verbatim)");
    private static final String STYLE = "这是实时中文电话。第一句直接给出具体结论、关键数值或可行办法，"
            + "再按需补一句理由。普通问题用一到两句自然短句说完，尽量在三十五个汉字内。"
            + "不复述问题、不用开场白或小标题。用户明确要求的内容、必要条件和风险说明不能省略。";
    private static final String LATEST = "前面的提问只提供背景。即使上一问还没播出，也只回答最后一个完整问题。"
            + "上一问的指代对象要保留，不要先讲上一问的原理。若只是续说，合并理解后再答。";

    private static final Pattern ADVICE=Pattern.compile(
            "怎么|怎样|如何|哪种|用什么|需要什么|准备什么|有什么(?:办法|建议|诀窍)|要注意|带什么|选什么");
    private static final Pattern COMPOSING=Pattern.compile(
            "写一|帮.{0,4}写|草拟|起草|拟一|代写|润色|改写|创作|编一|贺词|祝福|寄语|感谢信|邀请函|邮件|文案");

    // 第一小句能单独听懂。保留已有格式、审核及完整回答要求，不设置新的字数上限。
    static void firstAdvice(StringBuilder rule,String question) {
        if (ADVICE.matcher(question).find() && !COMPOSING.matcher(question).find())
            rule.append(" 先给出一个能单独听懂的具体做法，不复述场景或先报标题。"
                    + "需要澄清或核实时先说明，保留必要的条件、步骤和风险提示。");
    }

    private static final Pattern METHOD=Pattern.compile("怎么|如何|怎样|方法|做法|操作步骤");
    private static final Pattern FORMAT=Pattern.compile(
            "逐字|翻译|复述|原文|原话|这几(?:个字|句话)|原样|照读|读出|格式|字数|慢速|放慢|慢一点|几句"
            + "|[一二两三四五六七八九十0-9]+(?:个?字|句话?|条|步)|[“”‘’「」『』]|(?i:verbatim|json)");

    // 只用于整段批准后的自然断句。严格格式、听写、代写与具体字数保持原投递方式。
    static boolean asksMethod(String question) {
        return question.length()<=180 && !FORMAT.matcher(question).find()
                && !COMPOSING.matcher(question).find() && METHOD.matcher(question).find();
    }

    // 识别问句后续说的限制，给出组织方式，不拼入来电文字，也不向未知条件补值。
    private static final Pattern ADDED_LIMIT=Pattern.compile(
            "不能|不可|不方便|不适合|没法|只有|至多|最多|必须|得带|还得|不超过|至少|需要照顾|有限制");
    static void addedLimit(StringBuilder rule,String question) {
        if (question.length()>240 || COMPOSING.matcher(question).find()) return;
        int end=question.indexOf('？');
        if (end<0) end=question.indexOf('?');
        if (end<0) end=question.indexOf('，');
        if (end<0) end=question.indexOf(',');
        if (end<1) return;
        String ask=question.substring(0,end);
        if ((ADVICE.matcher(ask).find() || ask.contains("哪"))
                && ADDED_LIMIT.matcher(question.substring(end+1)).find())
            rule.append(" 问句后的追加条件同样有效。直接给出符合这些条件的办法，"
                    + "让来电人能听出每个限制如何得到照顾，无须重述问题。");
    }

    private SpokenBrevity() {}

    static void append(StringBuilder rule,String instruction,String question,List<Map<String,String>> history) {
        if (DETAILED.matcher(instruction).find() || DETAILED.matcher(question).find()) return;
        rule.append('\n').append(STYLE);
        if (!history.isEmpty()) rule.append('\n').append(LATEST);
    }
}
