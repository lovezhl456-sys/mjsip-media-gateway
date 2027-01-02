package com.remond.speechgateway.media;

import com.remond.speechgateway.media.engine.G711;

import com.remond.voicetest.MediaOffer;
import com.remond.voicetest.RtpStream;
import com.remond.voicetest.VoiceWriter;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/** WS 媒体适配器。ACK 和上行 PCM 同序投递，网络读线程不运行推理或播放回执。 */
public final class WsRtpMediaSession implements MediaSessionPort {
    private static final long FRAME = 20_000_000L;
    private final MediaOffer offer;
    private final String answer;
    private final VoiceWriter writer;
    private final RtpStream incoming;
    private final ArrayBlockingQueue<PcmPacket> uplink = new ArrayBlockingQueue<>(4);
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    private volatile Consumer<PcmPacket> listener;
    private volatile Consumer<DtmfPacket> keypad;
    private volatile long received;
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean closed, failed;
    private Thread dispatcher;

    public WsRtpMediaSession(MediaOffer offer, VoiceWriter writer) {
        this.offer = offer;
        this.answer = offer.answer();
        this.writer = writer;
        incoming = new RtpStream(offer.payloadType());
    }

    private com.remond.speechgateway.media.dsp.AcousticProcessor.Mode front =
            com.remond.speechgateway.media.dsp.AcousticProcessor.Mode.configured();
    @Override public com.remond.speechgateway.media.dsp.AcousticProcessor.Mode frontend() {return front;}
    public void configure(int frames, String mode) {
        front=com.remond.speechgateway.media.dsp.AcousticProcessor.Mode.valueOf(mode.toUpperCase(java.util.Locale.ROOT));
        configure(frames);
    }
    @Override public java.util.Map<String,Long> audioMetrics() {
        return java.util.Map.of("payloadType",(long)offer.payloadType(),"clockRate",8000L,"pcmRate",8000L,
                "arrived",received,"wsSkipped",skipped(),"wsDiscarded",discarded());
    }
    public void configure(int frames) {
        if (frames!=3) writer.signal("{\"type\":\"buffer\",\"frames\":"+frames+"}");
    }

    public MediaOffer offer() { return offer; }
    @Override public String localRtpAddress() { return "ws:voice-test"; }
    @Override public String sdpAnswer() { return answer; }
    @Override public long receivedRtpPackets() { return received; }
    public long skipped() { return incoming.skipped(); }
    public long discarded() { return dropped.get(); }
    public boolean failed() { return failed; }

    @Override public void setPcmListener(Consumer<PcmPacket> callback) { listener = callback; }
    @Override public void setDtmfListener(Consumer<DtmfPacket> callback) {
        keypad = callback;
    }

    /** 浏览器使用私有 WS 控制消息。原生 SIP 的 telephone-event 协商与收包不受影响。 */
    public void key(String digit) {
        var sink = keypad;
        if (!closed && sink != null) sink.accept(new DtmfPacket(digit, 100));
    }

    public void receive(ByteBuffer packet) {
        if (closed) return;
        long now = System.nanoTime();
        byte[] pcm = G711.decode(incoming.accept(packet), offer.payloadType());
        received++;
        PcmPacket frame = new PcmPacket(pcm, 8000, now);
        if (!uplink.offer(frame)) {
            if (uplink.poll() != null) dropped.incrementAndGet();
            uplink.offer(frame);
        }
    }

    @Override public synchronized void dispatchSipAnswer(Runnable callback) {
        if (closed || dispatcher != null) return;
        dispatcher = Thread.ofVirtual().name("voice-test-uplink").start(() -> dispatch(callback));
    }

    private void dispatch(Runnable callback) {
        try {
            if (closed) return;
            callback.run();
            writer.start(offer.payloadType());
            long previous = 0;
            while (!closed) {
                PcmPacket frame = uplink.poll(100, TimeUnit.MILLISECONDS);
                if (frame == null) continue;
                // 允许采集时钟的小幅抖动，长卡顿只保留新鲜语音，不突发回灌。
                long wait = previous + FRAME * 3 / 4 - System.nanoTime();
                if (wait > 0) LockSupport.parkNanos(this, wait);
                if (closed) break;
                if (System.nanoTime() - frame.timestampNs() > 4 * FRAME) {
                    dropped.incrementAndGet();
                    continue;
                }
                previous = System.nanoTime();
                listener.accept(frame);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!closed) failed = true;
        } catch (RuntimeException error) {
            failed = true;
        } finally {
            done.complete(null);
        }
    }

    @Override public boolean offerPcm(long generation, byte[] pcm) {
        return offerPcm(generation, pcm, null);
    }
    @Override public boolean offerPcm(long generation, byte[] pcm, Runnable receipt) {
        return !closed && writer.offer(generation, G711.encode(pcm, offer.payloadType()), receipt);
    }
    @Override public boolean offerModelPcm(long generation, byte[] pcm, Runnable receipt) {
        return offerPcm(generation, pcm, receipt);
    }
    @Override public boolean hasQueuedModelAudio(long generation) { return writer.pending(generation); }
    @Override public void advanceGeneration(long next) { writer.advance(next); }
    @Override public void discardQueuedUplink() { uplink.clear(); }
    @Override public CompletionStage<Void> callbacksStopped() {
        return done.thenCombine(writer.callbacksStopped(), (a,b) -> null);
    }
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        writer.stopAudio();
        uplink.clear();
        if (dispatcher == null) done.complete(null);
        else LockSupport.unpark(dispatcher);
    }
}
