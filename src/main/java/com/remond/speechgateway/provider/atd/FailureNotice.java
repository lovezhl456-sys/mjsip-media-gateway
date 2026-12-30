package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.SpeechBackend.Output;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** 固定提示独占自己的播放状态。只在本通事件队列上处理，既不复用业务回答，也不写入历史。 */
final class FailureNotice {
    private static final int FRAME_BYTES=960; // 24 kHz，单声道 PCM16，20 ms
    private static final long LIMIT_NS=8_000_000_000L;
    final long id;
    private final long generation, started;
    private final LongSupplier allowed;
    private final Output output;
    private final Consumer<Runnable> dispatch;
    private final Consumer<String> trace;
    private final Runnable finish;
    private byte[] audio;
    private int offset, pending;
    private boolean sent, finished;

    FailureNotice(long id, long generation, long started, LongSupplier allowed, Output output,
                  Consumer<Runnable> dispatch, Consumer<String> trace, Runnable finish) {
        this.id=id;
        this.generation=generation;
        this.started=started;
        this.allowed=allowed;
        this.output=output;
        this.dispatch=dispatch;
        this.trace=trace;
        this.finish=finish;
    }

    void accept(byte[] pcm) {
        if (finished || audio!=null) return;
        if (pcm==null || pcm.length>6*48000 || (pcm.length&1)!=0 || silent(pcm)) {
            end("notice_failed");
            return;
        }
        audio=pcm;
        send();
    }

    private static boolean silent(byte[] pcm) {
        for (byte value:pcm) if (value!=0) return false;
        return true;
    }

    private void send() {
        while (!finished && pending<3 && offset<audio.length) {
            if (generation!=allowed.getAsLong()) { interrupt(); return; }
            byte[] frame=Arrays.copyOfRange(audio,offset,offset+FRAME_BYTES);
            offset+=FRAME_BYTES;
            pending++;
            try {
                if (output.offerModelAudio(generation,frame,24000,()->dispatch.accept(this::receipt))) continue;
            } catch (RuntimeException ignored) {
                // 输出已关闭。不能重试不确定是否发送成功的帧。
            }
            end("notice_failed");
        }
    }

    private void receipt() {
        if (finished) return;
        if (generation!=allowed.getAsLong()) { interrupt(); return; }
        if (!sent) { sent=true; trace.accept("notice_first_sent"); }
        pending--;
        if (pending==0 && offset>=audio.length) end("notice_done");
        else send();
    }

    void watch(long time) {
        if (generation!=allowed.getAsLong()) interrupt();
        else if (time-started>=LIMIT_NS) end("notice_timeout");
    }

    void interrupt() { end("notice_interrupted"); }

    private void end(String mark) {
        if (finished) return;
        finished=true;
        audio=null;
        trace.accept(mark);
        finish.run();
    }
}
