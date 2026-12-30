package com.remond.speechgateway.media;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

public interface MediaSessionPort extends AutoCloseable {

    String localRtpAddress();

    String sdpAnswer();

    long receivedRtpPackets();

    void setPcmListener(Consumer<PcmPacket> listener);

    void setDtmfListener(Consumer<DtmfPacket> listener);

    boolean offerPcm(long generation, byte[] pcm8kFrame);

    default boolean offerPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return offerPcm(generation, pcm8kFrame);
    }

    default boolean offerModelPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return offerPcm(generation, pcm8kFrame);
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
