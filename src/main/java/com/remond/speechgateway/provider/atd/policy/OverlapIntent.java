package com.remond.speechgateway.provider.atd.policy;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** 短音识别只辅助让话，不能替代主识别的最终提问。 */
final class OverlapIntent {
    private static final Pattern ACK = Pattern.compile(
            "(?:(?>uhuh|huh|uh|mhm|mm|hmm|yeah|yep|yes|okay|ok|right|sure|i see|go on|keep going|got it|alright|aha|ah|oh"
            + "|嗯|唔|好的?|对|是的?|明白了?|知道了?|继续|你说|没错|我在听|哦|行)\\s*+)++"
            + "|(?:你先|您先|你继续|请继续)(?:说|讲)[呀啊吧]*");
    private static final Pattern ASIDE = Pattern.compile(
            "^(?:(?:mom|mommy|dad|daddy|mum|honey|sweetheart|thanks mom|thanks dad)(?: |$)|we (?:should|could|have to)\\b"
            + "|who (?:left|used|took|put)\\b|he |she |they |(?!please |you |can |could |just )[a-z]{3,15} "
            + "(?:bring|close|water|feed|open|grab|pass|tell|please|take|hand|check|put|give|turn)\\b)"
            + "|妈妈|爸爸|小朋友|你们|你俩|跟你说|我在通话|等我一下");
    private static final Pattern REQUEST = Pattern.compile(
            "\\b(?:stop|wait|pause|hold|excuse|sorry|actually|instead|i mean|listen|no|before|cancel|change|rather|just a moment"
            + "|by the|let me|what about|how about|can (?:we|you|i)|could (?:we|you|i)|would (?:we|you)|i (?:need|want|have)|don t)\\b"
            + "|停|等|先别|慢着|打断|不对|不是|改成|取消|别说|先听|听我说|听一下|让我说|打住|我想|我问|换个|抱歉|问一下|重新|说错|改一下"
            + "|先问|再问|想问|问个|借问|插一句|不约了|算了|不用了|改为|改到|换成|我还想|请加上|加一(?:个|把|张)|补充一下|还要|我再补充");
    private static final Pattern PAUSE = Pattern.compile("(?:wait|hold on|stop|pause|stop talking) please");

    static String classify(String text) {
        if (text==null || text.isBlank()) return "unknown";
        String words = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").strip().replaceAll("(?<=\\p{IsHan}) (?=\\p{IsHan})","");
        if (words.isEmpty()) return "unknown";
        if (words.length()<=100 && ACK.matcher(words).matches()) return "ack";
        if (PAUSE.matcher(words).matches()) return "request";
        if (ASIDE.matcher(words).find()) return "aside";
        return REQUEST.matcher(words).find() ? "request" : "unknown";
    }

    // 用于选择下一次短识别的取音位置。单个代词、常见应声或尚未说完的语气词无需抢先复听。
    static boolean reviewOpening(String text) {
        if (text==null || text.length()>8) return false;
        String words=text.strip().replaceAll("[，,。.!！]+$","");
        return words.length()==2 && "你您我".indexOf(words.charAt(0))>=0
                && Character.UnicodeScript.of(words.charAt(1))==Character.UnicodeScript.HAN
                && "我你您他她它们这那跟和把给从向也就在再听说对好是嗯恩哦啊哎哇哈唔哟呃欸呀嘛呢吧去".indexOf(words.charAt(1))<0
                && "问想要能请需先得没不别停错改".indexOf(words.charAt(1))<0;
    }

    private OverlapIntent() {}
}
