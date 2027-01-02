package com.remond.speechgateway.service;

import com.remond.speechgateway.media.DtmfPacket;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.support.CloseCompletion;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 在媒体端口控制时间点，沿用真实会话、清理线程和关闭结果回放。 */
class ControlledMediaPort implements MediaSessionPort {
    final AtomicInteger closes = new AtomicInteger();
    private final CloseCompletion closing = new CloseCompletion();
    private Consumer<PcmPacket> packets;
    Runnable onCut = () -> {};
    int offered;
    RuntimeException failure;

    void speak(long timestamp) {
        byte[] pcm = new byte[320];
        pcm[1] = 16;
        packets.accept(new PcmPacket(pcm, 8000, timestamp));
    }

    @Override public String localRtpAddress() { return "127.0.0.1:42000"; }
    @Override public String sdpAnswer() { return "v=0\r\n"; }
    @Override public long receivedRtpPackets() { return 0; }
    @Override public void setPcmListener(Consumer<PcmPacket> listener) { packets = listener; }
    @Override public void setDtmfListener(Consumer<DtmfPacket> listener) {}
    @Override public void discardQueuedUplink() { onCut.run(); }
    @Override public boolean offerPcm(long gen, byte[] pcm) { offered++; return true; }
    @Override public void advanceGeneration(long generation) {}
    @Override public void dispatchSipAnswer(Runnable callback) { callback.run(); }

    @Override public void close() {
        if (!closing.tryBegin()) {
            closing.awaitUnlessOwner();
            return;
        }
        closes.incrementAndGet();
        closing.complete(failure);
        if (failure != null) throw failure;
    }
}
