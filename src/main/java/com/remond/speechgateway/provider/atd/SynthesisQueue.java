package com.remond.speechgateway.provider.atd;

import java.util.ArrayDeque;

/** 每个已提交答复独占。只在放音缓冲不足两秒时申请下一段，打断即随答复一起释放。 */
final class SynthesisQueue {
    private static final int LOW_WATER_FRAMES = 100;
    private static final int MAX_CHARS = 4096;
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private String requested;
    private int total;

    void add(String text) {
        if (text.isBlank() || text.length()>1500 || total+text.length()>MAX_CHARS) {
            throw new IllegalArgumentException("segment size");
        }
        total += text.length();
        pending.addLast(text);
    }

    String next(int bufferedFrames) {
        if (requested!=null || bufferedFrames>=LOW_WATER_FRAMES) return null;
        requested = pending.pollFirst();
        return requested;
    }

    void returned(String text) {
        if (requested==null || !requested.equals(text)) throw new IllegalArgumentException("unexpected synthesis");
        requested = null;
    }

    boolean hasSegments() { return total>0; }

    boolean drained() { return requested==null && pending.isEmpty(); }
}
