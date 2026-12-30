package com.remond.speechgateway.provider.conversation;

import java.util.regex.Pattern;

/** 仅根据本轮已经抵达的短语判断句法是否闭合。问号可能由识别器自动添加，不作为充分证据。 */
public final class MandarinBoundary {
    // 介词、情态动词、连接词、量词后通常缺宾语或谓语。短答和独立的反问须单独放过。
    private static final Pattern OPEN=Pattern.compile(
            "(?:根据|依据|通过|对于|关于|作为|由于|随着|除了|以及|从而|按照|包括|譬如|取决于|适用于|用于|在于|"
            + "比起|相对于|前提是|尤其是|到底是|主要是|到底应该|应该|需要先|如果|假如|要是|即使|虽然|不论|"
            + "要不要先|必须|可以先|接下来要|我打算|我想要|我觉得|我想知道|麻烦帮我|我想问)$");
    private static final Pattern COUNT=Pattern.compile("(?:[这那]一?|[一两])(?:套|份|支|张|部|家|款|条|本|名|所|种|件|场|项|台|瓶|位|段|块|门|双|根|个)$");
    private static final Pattern QUESTION=Pattern.compile(
            "怎么|怎样|为何|为什么|如何|是否|能否|能不能|可不可以|有没有|会不会|什么|哪些|哪里|哪儿|多少|多久|多远|"
            + "几[点岁天月本辆件次个时]|[吗呢么嘛]$|请问|请教|请推荐|请给|告诉我|想了解");
    private static final Pattern COMPLETE=Pattern.compile(
            "(?:吗|呢|嘛|了吗|怎样|怎么样|怎么做|怎么办|如何|好不好|可以不|行不行|多大|多少|几[岁次个]|到哪儿|在哪里|为什么|凭什么|什么时候|怎么回事|(?:怎么|哪里|哪儿|为什么|谁|何时|什么时候).{0,14}的)$");
    private static final Pattern DIRECT=Pattern.compile(
            "(?:^|我|你|他|她)(?:说|叫|说了|要|想要|喜欢|想|问|有|知道|干|是)什么$|"
            + "(?:好|是|行|可以|需要|肯定|确定|真的|确实|知道|明白|对|选这[个件]|选那[个件])的$|(?:只要|就要|要|给我|来|就选|选|换成|改为)(?:这一?|那一?|一|两)(?:份|件|个|张|本|位|套|款|条|瓶)$|"
            + "(?:第[一二两三四五六七八九十]|[前后]面?那)(?:个|件|位|项|种|家|部|张|条|份|本|套|款)$");
    private static final Pattern FRAGMENT=Pattern.compile(
            "(?:的|还是|或者是|从.{1,28}到|(?:在|当|事件|过程|比赛|活动|期间|操作|使用|讨论|工作).{0,25}中|"
            + "(?:哪些|哪种|哪类|什么样的)|(?:要|应当|应该|需要|该|得|主要|先).{0,6}什么|"
            + "(?:应该|可以|需要|首先|要|能否|如何|为什么).{0,5}(?:处理|选择|使用|强调|关注|注意|考虑|准备|针对|判断|了解))$");

    private static final Pattern NEXT=Pattern.compile(
            "^(?:先别|先不|算了|取消|不用了|换个|另(?:一个|一件)|不说|新的?问题|对了|打住|改问|重新开始|问你一个)");
    private static final Pattern DEPENDENT=Pattern.compile(
            "^(?:的|和|以及|或者|还要|也要|还得|而且|但是|只要|不要|不含|除了|再加|改为|改成|补充|前者|后者|那[个种]|这[个种]|适合|有没有|什么时候|到底)");

    /** 仅限同次尚未消费的转写，绝不越过已播放的答复或另起话题。 */
    public static boolean joins(String prefix, String tail, long gapMs) {
        if (gapMs<0 || gapMs>3600 || prefix.isBlank() || tail.isBlank()
                || prefix.length()>180 || tail.length()>180) return false;
        String s=tail.stripLeading().replaceFirst("^[，。？！、,!?… ]+", "");
        if (NEXT.matcher(s).find()) return false;
        State before=classify(prefix);
        return before==State.OPEN || before==State.TOPIC ||
                before!=State.QUESTION && DEPENDENT.matcher(s).find();
    }

    private MandarinBoundary() {}

    public enum State { OPEN, TOPIC, QUESTION, NORMAL }

    public static State classify(String text) {
        if (text.isBlank() || text.length()>180) return State.NORMAL;
        String s=text.replaceAll("[\\p{P}\\s]","");
        if (s.length()<3 || !s.matches(".*\\p{IsHan}.*")) return State.NORMAL;
        if (s.endsWith("然后就是") || s.endsWith("我想说")) return State.OPEN;
        if (COMPLETE.matcher(s).find()) return State.QUESTION;
        if (DIRECT.matcher(s).find()) return State.NORMAL;
        if (COUNT.matcher(s).find() || FRAGMENT.matcher(s).find() || OPEN.matcher(s).find()) return State.OPEN;
        if (QUESTION.matcher(s).find()) return State.QUESTION;
        // 名词短语可能只说了对象。对明确命令、改口、短确认和数值回答不延长。
        if (s.length()>=5 && s.length()<=38 && s.indexOf('的')>0 &&
                !s.matches(".*(?:告诉|麻烦|帮|请|查|要|能|改|换|取消|撤回|别|不要|找|推荐|解释|回答|打开|关闭|[了吧呀啊])\\S*"))
            return State.TOPIC;
        return State.NORMAL;
    }

}
