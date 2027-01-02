package com.remond.speechgateway.provider;

import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.voice.trace.VoiceTrace;
import java.util.List;
import java.util.function.LongSupplier;

/** Per-call model session. Audio callbacks must return without network I/O. */
public interface SpeechBackend extends AutoCloseable {

    SpeechBackend IDLE = new SpeechBackend() {
        @Override public void accept(long generation, PcmPacket packet) {}
        @Override public void interrupt(long generation) {}
        @Override public void close() {}
        @Override public SpeechStatus status() { return SpeechStatus.WAITING_AGENT; }
    };

    /** 入口处于本腿媒体锁内。每帧通常 20 ms，阻塞推理和网络请求应投递到可取消的有界队列。 */
    void accept(long generation, PcmPacket packet);

    /** Reports admission of this frame at the backend boundary. */
    interface MeasuredInput extends SpeechBackend {
        boolean offerInput(long generation, PcmPacket packet);
        default boolean acceptsIdleBurst() { return false; }
        @Override default void accept(long generation, PcmPacket packet) {
            offerInput(generation, packet);
        }
    }

    /** 采样可与收音、关闭并发。返回已冻结的本通指标，不以查询驱动状态变化。 */
    default java.util.Map<String,Long> acousticMetrics() {return java.util.Map.of();}
    default void answered() {}

    /** 即将保持、桥接、播放提示或静音。只能更新本通状态或投递事件。 */
    default void controlSuspended() {}
    /** 旧代次已撤回。遇到切换异常可能以新代次再恢复一次。 */
    default void resumedAfterHold() {}

    default void dtmf(String digit) {}

    /** 仅排队时可用的退出键。人工桥接收到的按键不交给 AI。 */
    default void heldDtmf(String digit) {}

    default boolean hangupRequested() { return false; }

    default boolean usesTelephonePcm() {
        return false;
    }

    default boolean allowsExternalPlaybackControl() {
        return true;
    }

    /** Error code for an unsupported external interrupt, or null when it is allowed. */
    default String externalInterruptConflict() {
        return null;
    }

    void interrupt(long generation);

    /** Drops unsent telephone input captured before an accepted external interrupt. */
    default void discardTelephoneInputBefore(long cutNanos) {}

    /** 在返回前同步调用且只调用一次切代操作。后端播放锁先于会话锁获取，不得保留回调。 */
    default long interruptExternally(LongSupplier advanceGeneration) {
        return advanceGeneration.getAsLong();
    }

    default SpeechStatus status() {
        return SpeechStatus.READY;
    }

    default List<LiveProbeEvent> liveProbeEvents() {
        return List.of();
    }

    default List<TranslationCaption> translationCaptions() {
        return List.of();
    }

    record TranslationCaption(String kind, String sourceTurn, String runId, String text, boolean complete) {}

    record LiveProbeEvent(long sequence, String kind, String delegationId, long atMillis) {}

    /** 停止接纳新任务。即使取消失败也应逐项关闭，保留已经开始的用量清算。 */
    @Override
    void close();

    static VoiceTrace.Call trace(Output output) {
        return output instanceof TracedOutput traced ? traced.timing() : VoiceTrace.NOOP;
    }

    interface TracedOutput extends Output {
        VoiceTrace.Call timing();
        /** 只读取得当前通话的诊断实例，不传递 SIP 标识或端点。 */
        default CallJournal journal() { return CallJournal.disabled(); }
    }

    /** 只有接纳时已进入关闭阶段的会话才返回 CLOSED。QUEUED 不代表已经发出。 */
    enum FrameAdmission { QUEUED, REJECTED, CLOSED }

    /** 回执携带实际入队的电话参考音，独立合成测试入口可只回报发送完成。 */
    @FunctionalInterface
    interface TelephoneReceipt extends Runnable {
        void sent(byte[] reference8k);
        @Override default void run() { sent(null); }
    }

    interface Output {
        default com.remond.speechgateway.media.dsp.AcousticProcessor.Mode frontend() {
            return com.remond.speechgateway.media.dsp.AcousticProcessor.Mode.configured();
        }

        default void scene(String event,String scene,long ref,long generation) {}
        void play(long generation, byte[] pcm16le, int sampleRate);
        /** Queues one 20 ms frame. A receipt runs only after its RTP datagram is sent. */
        default boolean offerModelAudio(long generation, byte[] pcm16le, int sampleRate, Runnable transmitted) {
            play(generation, pcm16le, sampleRate);
            return true;
        }
        default FrameAdmission admitModelAudio(long generation, byte[] pcm16le, int sampleRate, Runnable transmitted) {
            return offerModelAudio(generation, pcm16le, sampleRate, transmitted)
                    ? FrameAdmission.QUEUED : FrameAdmission.REJECTED;
        }
        /** A control tone uses the speech queue and its receipts, but is removed before browser playback. */
        default boolean offerPlaybackCue(long generation, byte[] pcm16le, int sampleRate, Runnable transmitted) {
            return offerModelAudio(generation, pcm16le, sampleRate, transmitted);
        }
        default boolean hasQueuedModelAudio(long generation) {
            return false;
        }
        void transcript(long generation, String text);
        long interrupt(String reason);
        default long interruptIfCurrent(long generation, String reason) {
            return interrupt(reason);
        }
    }
}
