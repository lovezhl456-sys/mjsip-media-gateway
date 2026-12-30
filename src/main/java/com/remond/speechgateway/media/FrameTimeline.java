package com.remond.speechgateway.media;

import java.io.PrintStream;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/** 隔离回环的逐帧时序。只传数值，媒体线程不写日志，也不等待队列腾出位置。 */
public final class FrameTimeline {
    enum Step { OPEN, INPUT, MODEL, QUEUE, PICK, SEND, RECEIPT, READ, LOCAL, SHADOW, CLOSE,
        GUARD, OVERFLOW, FLUSH, IDLE_DRAIN, FORWARD, ATD_INPUT, LISTEN, FINAL, RESULT, DRAFT, WITHDRAW, COMMIT, SYNTH, AUDIO, EMPTY, SILENT, SYNTH_FAILED, REPLY_TIMEOUT, REFILL, FAILED,
        ACK_QUERY, ACK_CUT, ACK_SKIP, ACK_BEGIN, ACK_SENT, ACK_END, REPLY_SENT, TRIM, DYNAMIC, DYNAMIC_LOW, GUARDED, PREVIEW, EOT, LAST_VOICE, PAUSE_OK, RESUME_OK,
        SPEECH_VOTE, TAKE_VOTE, PAUSE_VOICE, PAUSE_WORDS, BACKCHANNEL, SHORT_TEXT, PART_TEXT, LOW_END, HOLD_RELEASE, FLOOR_TAKEN }
    private record Point(long time, Step step, int port, long value, long other) {}
    private static final FrameTimeline LOCAL = start();
    static final boolean ACTIVE = LOCAL != null;
    private final ArrayBlockingQueue<Point> queue;
    private final AtomicLong lost = new AtomicLong();

    FrameTimeline(int capacity) {
        queue = new ArrayBlockingQueue<>(capacity);
    }

    static boolean selected(Map<String,String> env) {
        return "on".equals(env.get("MJSIP_FRAME_TIMING")) && "127.0.0.1".equals(env.get("HTTP_BIND_IP"))
                && "127.0.0.1".equals(env.get("RTP_BIND_IP")) && "127.0.0.1".equals(env.get("SIP_BIND_IP"));
    }

    private static FrameTimeline start() {
        if (!selected(System.getenv())) return null;
        var sink = new FrameTimeline(4096);
        var writer = new Thread(() -> sink.drain(System.out), "gateway-frame-timing");
        writer.setDaemon(true);
        writer.start();
        return sink;
    }

    static void mark(Step step, int port, long value, long other) {
        if (LOCAL != null) LOCAL.offer(System.nanoTime(), step, port, value, other);
    }

    /** 内线接入端按业务端口、原包序号及 RTP 时钟与对端 SEND 对齐。 */
    public static void received(int port, int sequence, int timestamp, boolean local) {
        mark(local ? Step.LOCAL : Step.READ, port, sequence, Integer.toUnsignedLong(timestamp));
    }

    public static void standby(int port, int sequence, int timestamp) {
        mark(Step.SHADOW, port, sequence, Integer.toUnsignedLong(timestamp));
    }

    // 只保留三个位：非零、平均绝对值达到近端提示线、峰值超过测试识别线。不能还原声音。
    static int activity(byte[] pcm) {
        int total = 0, peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int level = Math.abs((short) ((pcm[i] & 255) | (pcm[i + 1] << 8)));
            total += level;
            peak = Math.max(peak, level);
        }
        return peak == 0 ? 0 : 1 | (total >= pcm.length / 2 * 115 ? 2 : 0) | (peak > 1500 ? 4 : 0);
    }

    public static void forwarded(int businessPort, int sequence, byte[] pcm, boolean fill, boolean digit) {
        if (ACTIVE) mark(Step.FORWARD, businessPort, sequence & 65535,
                (digit ? 16 : activity(pcm)) | (fill ? 8 : 0));
    }

    public static void detector(int tag, long capture, byte[] filtered, boolean sustained) {
        if (ACTIVE) mark(Step.ATD_INPUT, tag, capture, activity(filtered) | (sustained ? 8 : 0));
    }

    public enum Turn { LISTEN, FINAL, RESULT, DRAFT, WITHDRAW, COMMIT, SYNTH, AUDIO, EMPTY, SILENT, SYNTH_FAILED, REPLY_TIMEOUT, REFILL, FAILED,
        ACK_QUERY, ACK_CUT, ACK_SKIP, ACK_BEGIN, ACK_SENT, ACK_END, REPLY_SENT, TRIM, DYNAMIC, DYNAMIC_LOW, GUARDED, PREVIEW, EOT, LAST_VOICE, PAUSE_OK, RESUME_OK,
        SPEECH_VOTE, TAKE_VOTE, PAUSE_VOICE, PAUSE_WORDS, BACKCHANNEL, SHORT_TEXT, PART_TEXT, LOW_END, HOLD_RELEASE, FLOOR_TAKEN }

    public static void decision(int tag, Turn turn, long owner, long through) {
        if (ACTIVE) mark(Step.valueOf(turn.name()), tag, owner, through);
    }

    void offer(long now, Step step, int port, long value, long other) {
        if (!queue.offer(new Point(now, step, port, value, other))) lost.incrementAndGet();
    }

    void writeNext(PrintStream out, long process) throws InterruptedException {
        Point r = queue.take();
        out.println("MEDIA_FRAME " + process + " " + r.time + " " + r.step + " " + r.port
                + " " + r.value + " " + r.other + " " + lost.get());
    }

    private void drain(PrintStream out) {
        long pid = ProcessHandle.current().pid();
        try {
            while (!Thread.currentThread().isInterrupted()) writeNext(out, pid);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
