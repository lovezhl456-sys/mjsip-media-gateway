package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;

/**
 * 独立的句末证据。只用本通实际收到的 20 毫秒帧和当前识别窗口，不能以定时器补静音。
 * 是否清队、提问、授权和提交仍由话轮事件循环决定。
 */
final class AsrEndpoint {
    enum Decision { LISTEN, STABLE, FINALIZE }
    private static final long FRAME=20;
    static final long MIN_QUIET_MS=1200;
    private static final long QUESTION_MS=1280;
    private static final long REVIEWED_MS=1440;
    private static final long CAUTIOUS_MS=1920;
    private static final long LIMIT_MS=2560;

    private long previous=-1,quiet=-1,still=-1,firstMatch=-1,latest=-1;
    private int matches;
    private boolean ownsEnd;
    private boolean alone;

    AsrEndpoint(boolean alone) { this.alone=alone; }
    boolean alone() { return alone; }
    boolean ownsEnd() { return ownsEnd; }
    void detectorLost() { alone=true; }
    void claim() { ownsEnd=true; }

    void reset() {
        previous=quiet=still=firstMatch=latest=-1;
        matches=0;
        ownsEnd=false;
    }

    void frame(long at,long voice,boolean rising,double level) {
        if (previous>=0 && at<=previous) return;
        if (previous+FRAME!=at || at<=voice || rising) {
            quiet=still=-1;
            if (at<=voice || previous+FRAME!=at) firstMatch=latest=-1;
        }
        previous=at;
        if (at<=voice || rising) return;
        if (still<0) still=at-FRAME;
        if (!(level>=0 && level<56)) quiet=-1;
        else if (quiet<0) quiet=at-FRAME;
    }

    void transcript(long through,long voice,boolean repeated,boolean usable) {
        if (!usable || through<voice) { firstMatch=latest=-1;matches=0;return; }
        if (!repeated || firstMatch<0) {
            firstMatch=through;
            matches=1;
        } else if (through>latest) matches++;
        latest=through;
    }

    boolean hasQuiet(long voice,long now,long required) {
        return previous==now && quiet>=voice && now-quiet>=required;
    }

    boolean stable(long voice,long input) {
        return firstMatch>=voice && latest>firstMatch && latest<=input;
    }

    // 短追问、停顿后容易补条件的片段和精确字段必须保留更长的静音。只有完整咨询能走快路。
    static boolean ordinary(String text) {
        return text.length()<=96 && TurnIntent.words(text).length()>=6
                && QuestionTiming.settledQuestion(text) && !QuestionTiming.openAction(text)
                && !TurnIntent.unfinished(text) && !MandarinTurnPolicy.unfinished(text)
                && !ReplyPolicy.protectedQuestion(text) && !ReplyPolicy.needsMeasurementCheck(text);
    }

    // 更晚的覆盖仍逐字一致才增加确定性。同一缓存结果重复推送不跨过这道判断。
    private boolean sustained(long voice,long input) {
        return stable(voice,input) && matches>=3 && latest-firstMatch>=320;
    }

    boolean reviewable(long voice,long input,String text) {
        if (!sustained(voice,input) || !hasQuiet(voice,input,REVIEWED_MS)
                || TurnIntent.words(text).length()<6 || text.length()>96
                || ReplyPolicy.protectedQuestion(text) || ReplyPolicy.needsMeasurementCheck(text)
                || TurnIntent.unfinished(text) || MandarinTurnPolicy.unfinished(text)
                || QuestionTiming.openAction(text)) return false;
        return QuestionTiming.ordinary(text) || QuestionTiming.instruction(text);
    }

    Decision decide(long now,long voice,boolean eligible,boolean guarded) {
        if (ownsEnd || voice<0 || previous!=now || still<voice || now-still<MIN_QUIET_MS)
            return Decision.LISTEN;
        long question=sustained(voice,now) ? MIN_QUIET_MS : QUESTION_MS;
        if (eligible && !guarded && hasQuiet(voice,now,question) && stable(voice,now)) return Decision.STABLE;
        // 没有独立的完整问句时，只申请最终识别。半句、否定和继续发声仍须经统一审核。
        long deadline=guarded ? LIMIT_MS : CAUTIOUS_MS;
        return now-still>=deadline ? Decision.FINALIZE : Decision.LISTEN;
    }
}
