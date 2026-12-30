package com.remond.voicetest;

/** 单个发送者独占。媒体时钟和最早允许的下次发送时间分开，短暂停顿不永久推迟后续帧。 */
final class RtpPacer {
    private static final long FRAME = 20_000_000L;
    private long slot;
    private long earliest;

    RtpPacer(long now) {
        slot = earliest = now;
    }

    long waitNanos(long now) {
        return Math.max(slot - now, earliest - now);
    }

    /** 落后不足两个周期时平滑恢复，间隔至少半帧。长停顿才跳过已过期的时钟槽。 */
    int advance(long now) {
        long late = now - slot;
        int skipped = late < 2 * FRAME ? 0 : (int) (late / FRAME);
        slot += (skipped + 1L) * FRAME;
        return skipped;
    }

    void sent(long now) {
        earliest = now + FRAME / 2;
    }
}
