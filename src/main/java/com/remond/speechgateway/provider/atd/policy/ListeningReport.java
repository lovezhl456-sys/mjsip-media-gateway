package com.remond.speechgateway.provider.atd.policy;

import java.util.regex.Pattern;

/** 第一人称听记状态。只提供判轮线索，不能修订原始转写、办理状态或有效回答。 */
public final class ListeningReport {
    private ListeningReport() {}

    private static final String ACTION="(?:听明白|听清楚|听懂|记下(?:来)?|记住|记好|写下(?:来)?|抄好|记录好)";
    private static final String HEARD="(?:好[的嘞]?|行|嗯+|哦+|对的?|知道了|明白了)";
    private static final String COMPLETE="我(?:已经)?"+ACTION+"[了啦][啊呀哈]?";
    private static final Pattern CLEAR=Pattern.compile("(?:"+HEARD+")?("+COMPLETE+")");
    private static final Pattern COMPLETED_STATEMENT=Pattern.compile("(?:"+HEARD+")?(我[\\p{IsHan}]{1,10}了)");
    private static final Pattern STEM=Pattern.compile(HEARD+"我(?:已经)?(?:听|记|抄|写|记录|"+ACTION+")");
    private static final String UNCERTAIN="[\\p{IsHan}&&[^帮让给教替叫把别不没未但错漏忘改停谁问换要想能么吗怎何]]";
    private static final Pattern REVIEW=Pattern.compile(UNCERTAIN+"("+COMPLETE+")");
    private static final Pattern VERB=Pattern.compile(
            "(?:"+HEARD+"|[\\p{IsHan}&&[^帮让给教替叫把别不没但]])我(?:正在|在)?([听记写抄])(?:着|下)?[呢啊]?");

    public static boolean complete(String words) { return CLEAR.matcher(words).matches(); }
    /** 复用已认可的短应声。可带一次前置回应，仍必须是完整的第一人称陈述。 */
    public static boolean completedFeedback(String words,Pattern acknowledgements) {
        var statement=COMPLETED_STATEMENT.matcher(words);
        return statement.matches() && acknowledgements.matcher(statement.group(1)).matches();
    }

    public static boolean forming(String words) { return STEM.matcher(words).matches(); }
    public static char verb(String words) {
        var found=VERB.matcher(words);
        return found.matches()?found.group(1).charAt(0):0;
    }

    private static String clean(String text) {
        if (text==null || text.length()>24) return "";
        // 只去除语气停顿。疑问、否定、附加成分或省略号都必须导致整句匹配失败。
        return text.replaceAll("[，,。！! ]+","");
    }

    /** 单字引入的自述必须用同一录音独立复核，单路不够。 */
    public static boolean needsReview(String text) {
        String words=clean(text);
        return !complete(words) && REVIEW.matcher(words).matches();
    }

    public static boolean confirmed(String main,String independent) {
        String a=clean(main), b=clean(independent);
        var unclear=REVIEW.matcher(a);
        if (!unclear.matches() || complete(a)) return false;
        var clear=CLEAR.matcher(b);
        if (clear.matches() && clear.group(1).equals(unclear.group(1))) return true;
        // 鼻音可能在两路都被识别为人称。此时只能保留相同人称加相同的完整第一人称陈述。
        return a.equals(b) && "你您".indexOf(a.charAt(0))>=0;
    }
}
