package com.remond.speechgateway.sip;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/**
 * 仅用于托管的本机 9927。按原来的 20 ms 时钟续送内线切换期间的话音，
 * 不突发补包（接收端只有六帧队列）。由 GatewaySession 的本通代次锁串行访问。
 */
final class ReadbackInput {
    private record Frame(long time, byte[] pcm) {}
    private static final int HISTORY = 8;
    private static final int CAPACITY = 50;
    private static final long AGE = TimeUnit.SECONDS.toNanos(1);
    private final ArrayDeque<Frame> recent = new ArrayDeque<>();
    private final ArrayDeque<Frame> waiting = new ArrayDeque<>();
    private int quiet;
    private boolean started;

    byte[] next(long time, byte[] pcm, boolean connected) {
        if (pcm.length != 320) return null;
        // 保留至多 160 毫秒，覆盖发现进程退出与媒体线程退出之间的间隔。
        if (!connected) {
            if (!started) return null;
            if (waiting.isEmpty()) waiting.addAll(recent);
            recent.clear();
            remember(waiting, new Frame(time, pcm), CAPACITY);
            return null;
        }
        started = true;
        while (!waiting.isEmpty() && time - waiting.getFirst().time() >= AGE) waiting.removeFirst();
        if (!waiting.isEmpty()) {
            // 两侧 500 毫秒断句保护已满足后，仅追掉静音欠账，绝不压缩说话内容。
            if (recent.isEmpty() || quiet >= 26) {
                while (!waiting.isEmpty() && silent(waiting.getFirst().pcm())) waiting.removeFirst();
            }
            waiting.addLast(new Frame(time, pcm));
            var frame = waiting.removeFirst();
            quiet = silent(frame.pcm()) ? quiet + 1 : 0;
            remember(recent,frame,HISTORY);
            return frame.pcm();
        }
        quiet = 0;
        remember(recent,new Frame(time,pcm),HISTORY);
        return pcm;
    }

    private void remember(ArrayDeque<Frame> frames, Frame frame, int max) {
        if (frames.size() == max) frames.removeFirst();
        frames.addLast(frame);
    }

    private static boolean silent(byte[] pcm) {
        for (byte b : pcm) if (b != 0) return false;
        return true;
    }

    void clear() {
        started = false;
        quiet = 0;
        recent.clear();
        waiting.clear();
    }
}
