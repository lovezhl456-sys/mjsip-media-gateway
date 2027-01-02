package com.remond.speechgateway.provider.atd;

import java.util.regex.Pattern;

/** 只记录进度，不改变播放许可。过滤完整的客套分句，实际答复质量另由录音核对。 */
final class PlaybackEvidence {
    private static final Pattern FILLER=Pattern.compile(
            "(?:ok(?:ay)?|sure|well|um+|uh+|all right|of course|just a moment|one moment"
            +"|hold on|let me (?:check|think|see|look)|i see|got it|no problem|thanks?"
            +"|好的?|嗯+|啊+|哦+|没问题|稍等(?:一下)?|请稍等|我看一下|让我想想|收到|明白了?)");
    private final StringBuilder delivered = new StringBuilder();
    private boolean soundSent;
    private boolean firstClause;
    private boolean firstFrame;
    private boolean firstContent;

    record Receipt(boolean firstSound, boolean firstFrame, boolean firstContent) {}

    // 只有当前回答的发送回执才推进这份证据。承接语、入队成功和过期代次都不能调用它。
    Receipt transmitted(byte[] pcm, boolean meaningful, String sentence) {
        boolean sound = !soundSent && !silent(pcm);
        if (sound) soundSent = true;
        if (sentence != null) delivered.append(sentence);
        return new Receipt(sound, frame(), audible(meaningful, pcm));
    }

    static boolean silent(byte[] pcm) {
        for (byte value : pcm) if (value != 0) return false;
        return true;
    }

    String delivered() { return delivered.toString(); }
    boolean soundSent() { return soundSent; }
    boolean complete(String expected) { return soundSent && expected.contentEquals(delivered); }

    boolean clause() {
        if (firstClause) return false;
        firstClause=true;
        return true;
    }

    boolean frame() {
        if (firstFrame) return false;
        firstFrame=true;
        return true;
    }

    boolean audible(boolean meaningful, byte[] pcm) {
        if (firstContent || !meaningful) return false;
        for (int i=0;i+1<pcm.length;i+=2) {
            int sample=(pcm[i]&0xff)|(pcm[i+1]<<8);
            if (Math.abs(sample)>=328) {
                firstContent=true;
                return true;
            }
        }
        return false;
    }

    boolean contentSent() { return firstContent; }

    static boolean meaningful(String text) {
        String words=TurnIntent.words(text);
        return !words.isBlank() && !FILLER.matcher(words).matches();
    }
}
