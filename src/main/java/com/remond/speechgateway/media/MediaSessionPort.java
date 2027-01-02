package com.remond.speechgateway.media;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

public interface MediaSessionPort extends AutoCloseable {

    String localRtpAddress();

    /** 只有已建立的 SIP UDP 音频腿可以就地换端。静止期间撤销上一代播放。 */
    default boolean refreshRtp(com.remond.speechgateway.media.rtp.RtpEndpoint peer,Runnable cut) {
        return false;
    }

    String sdpAnswer();

    long receivedRtpPackets();
    default com.remond.speechgateway.media.dsp.AcousticProcessor.Mode frontend() {
        return com.remond.speechgateway.media.dsp.AcousticProcessor.Mode.configured();
    }
    default java.util.Map<String,Long> audioMetrics() {return java.util.Map.of();}

    void setPcmListener(Consumer<PcmPacket> listener);

    void setDtmfListener(Consumer<DtmfPacket> listener);

    boolean offerPcm(long generation, byte[] pcm8kFrame);

    /** 仅限独占播放的本机提示。等待回执的帧不能挤掉同一提示的前文。 */
    default int promptWindowFrames() { return 2; }

    default boolean offerPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return offerPcm(generation, pcm8kFrame);
    }

    default boolean offerModelPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return offerPcm(generation, pcm8kFrame);
    }

    /** 同一声音的带宽副本必须和 8 kHz 参考音共享一次出队与回执。 */
    default boolean offerWide(long generation,byte[] reference8k,byte[] wide16,Runnable transmitted,boolean model) {
        if (model) return offerModelPcm(generation,reference8k,transmitted);
        return transmitted==null?offerPcm(generation,reference8k):offerPcm(generation,reference8k,transmitted);
    }

    default boolean hasQueuedModelAudio(long generation) {
        return false;
    }

    void advanceGeneration(long generation);

    /** 仅在已核准的 G.711 上行使用，外部打断和转人工时放弃积压帧。 */
    default void protectG711Uplink() {}

    default void discardQueuedUplink() {}

    /** 仅支持接收成批输入的单向识别。未启用时不改变媒体节拍。 */
    default void enableIdleRecovery(java.util.function.BooleanSupplier eligible) {}

    default void enableIdleKeepalive() {}

    /** Schedules the one-time SIP answer notification on this call's media callback dispatcher. */
    void dispatchSipAnswer(Runnable callback);

    default CompletionStage<Void> callbacksStopped() {
        return CompletableFuture.completedFuture(null);
    }

    /** Stops new media callbacks and closes the media transport. */
    @Override
    void close();
}
