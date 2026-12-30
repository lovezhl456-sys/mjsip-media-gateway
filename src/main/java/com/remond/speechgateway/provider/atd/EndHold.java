package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;

/** 按已经处理的音频时钟等待。定稿可以并行，只有确认才允许提交。 */
final class EndHold {
    private static final long TICK_MS = 320;
    private final boolean enabled;
    private long until = -1;
    private long recoveryFrom = -1;
    private boolean detectorClosed;

    EndHold(boolean enabled) { this.enabled = enabled; }

    boolean begin(long end, JsonNode probability, boolean realEnd) {
        reset();
        // ATD 已关轮与是否需要概率复核是两件事。高置信结束也可能在定稿之前被续说撤回。
        detectorClosed=realEnd;
        if (!enabled || !probability.isNumber()) return false;
        double confidence = probability.doubleValue();
        if (!Double.isFinite(confidence) || confidence < 0 || confidence >= .90) return false;
        // 低置信多听三拍，中等置信多听一拍。缺失或非法的可选字段沿用原行为。
        until = end + (confidence < .60 ? 3 : 1) * TICK_MS;
        return true;
    }

    boolean holding(long through) { return until > through; }

    boolean singleTick(long end) { return until == end+TICK_MS; }

    boolean threeTicks(long end) { return until == end+3*TICK_MS; }

    // 只复核当前拍。先有近端停声和 ATD 预判，再有至少一整拍确认，合计至少两拍半。
    boolean measured(long end,long speech,long eager,long now) {
        return singleTick(end) && now>=end && now-end<TICK_MS && eager-speech>=TICK_MS/2
                && end-eager>=TICK_MS && end-speech>=TICK_MS*5/2;
    }

    void confirm(long through) {
        if (holding(through)) until=through;
    }

    boolean release(long through) {
        if (until < 0 || holding(through)) return false;
        until = -1;
        return true;
    }

    boolean continued(String token) {
        return until >= 0 && ("speak".equals(token) || "taken".equals(token) || "resumed".equals(token));
    }

    void reopen(long at) {
        // 检测器在上次 turn_end 已关轮。若续说漏掉新的 turn_start，不能永远等下一次关轮。
        if (detectorClosed || until >= 0) recoveryFrom = at;
        until = -1;
    }

    boolean awaitingRecovery() { return recoveryFrom>=0; }

    boolean recover(String token, long end, long lastSpeech) {
        if (recoveryFrom < 0) return false;
        if (!"silent".equals(token)) recoveryFrom = Math.max(recoveryFrom,end);
        if (end - Math.max(lastSpeech, recoveryFrom) < 3 * TICK_MS) return false;
        // 消费这次倒计时。补取定稿期间如果再次续说，原关轮事实仍允许重新计时。
        recoveryFrom=-1;
        return true;
    }

    void reset() { until = recoveryFrom = -1; detectorClosed=false; }
}
