package com.remond.speechgateway.provider.atd;

import java.util.regex.Pattern;

/** 仅在显式启动的中文直连评测版本中使用。只读已到达的声音与转写。 */
final class MandarinTurnPolicy {
    static final boolean ENABLED = Boolean.getBoolean("mjsip.atd.mandarinR2");
    private static final Pattern OPEN = Pattern.compile(
            "(?:然后|接着|再就是|就是说|也就是|主要是|特别是|比如说?|比方说|就是|因为|但是|所以|或者|要么|还有|我想说|我希望|我准备|请帮我|麻烦你|我需要|如果说|至于)(?:呃|嗯|唔|额)*$");
    private static final Pattern QUESTION = Pattern.compile(
            "^(?:呃|诶|哎|欸|嗯|那|那我|那你|请问|所以|可是|不过|对了|但是|另外|我想问|我问下){0,3}(?:怎么|为什|哪里|哪家|能不能|是不是|什么|我听说|可不可以|有没有|多少钱)");
    private static final Pattern SPECIAL = Pattern.compile("^(?:你问的是|我说的就是|原来如此|那就是这样|也就这样)$");
    private MandarinTurnPolicy() {}

    static boolean unfinished(String text) {
        String s = TurnIntent.words(text);
        return s.length() <= 256 && OPEN.matcher(s).find() && !SPECIAL.matcher(s).matches();
    }

    static boolean waiting(String text,long now,long lastSpeech,long terminal) {
        // 保留至少约三秒的续说机会。到期仍由原先提交路径决定如何回应。
        return now < Math.max(lastSpeech + 3520, terminal + 1600) && unfinished(text);
    }

    static boolean provisional(String text, long now, long onset, long last, long through) {
        if (onset < 0 || now - onset < 440 || now - last > 60 || now < last ||
                through < onset + 220 || now < through || now - through > 300 || text.length() > 96) return false;
        String words = TurnIntent.words(text);
        return words.length() >= 3 && QUESTION.matcher(words).find();
    }
}
