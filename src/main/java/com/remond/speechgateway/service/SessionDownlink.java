package com.remond.speechgateway.service;

import com.remond.speechgateway.diagnostics.signal.CallTrace;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.signal.StreamingResampler;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.voice.trace.VoiceTrace;
import io.micrometer.core.instrument.Counter;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** 只处理已获准的下行帧。每个方向单独重采样，发送回执不回取会话锁。 */
final class SessionDownlink {
    private final MediaSessionPort media;
    private final Codec codec;
    private final int modelSampleRate;
    private final VoiceTrace.Call timing;
    private final Counter outboundQueueDrops;
    private volatile CallTrace.Leg trace = CallTrace.Leg.OFF;
    private final AtomicLong firstAudio = new AtomicLong();
    private long lastDownlinkSample;
    private long lastDownlinkGeneration;
    private final StreamingResampler agentRate = new StreamingResampler();
    private final StreamingResampler speechRate = new StreamingResampler();
    private final StreamingResampler wideModelRate = new StreamingResampler();
    private final StreamingResampler referenceRate = new StreamingResampler();
    private final StreamingResampler modelRate = new StreamingResampler();
    private final PcmFrameAccumulator agentAccumulator;
    private final PcmFrameAccumulator outboundAccumulator;
    private final LongAdder fullScale = new LongAdder();
    private final LongAdder outputSamples = new LongAdder();

    private void measureOutput(byte[] pcm) {
        int hot=0;
        for (int i=0; i<pcm.length; i+=2) {
            int sample=(short)((pcm[i]&255) | pcm[i+1]<<8);
            if (Math.abs(sample)>=32636) hot++;
        }
        fullScale.add(hot);
        outputSamples.add(pcm.length/2);
    }

    SessionDownlink(MediaSessionPort media, Codec codec, int modelSampleRate, int maximumBuffered8kBytes,
                    Counter outboundQueueDrops, VoiceTrace.Call timing) {
        this.media = media;
        this.codec = codec;
        this.modelSampleRate = modelSampleRate;
        this.timing = timing;
        this.outboundQueueDrops = outboundQueueDrops;
        int agentRateFactor = modelSampleRate / 8_000;
        this.agentAccumulator = new PcmFrameAccumulator(320 * agentRateFactor,
                maximumBuffered8kBytes * agentRateFactor);
        int factor=codec.pcmRate()/8000;
        this.outboundAccumulator = new PcmFrameAccumulator(320*factor,maximumBuffered8kBytes*factor);
    }

    void observe(CallTrace.Leg leg) { trace = leg; }

    void metrics(Map<String, Long> data) {
        data.put("outputSamples",outputSamples.sum());
        data.put("nearFullScale",fullScale.sum());
    }

    void detachAgent() {
        agentAccumulator.clear();
        agentRate.reset();
    }

    void reset() {
        detachAgent();
        outboundAccumulator.clear();
        speechRate.reset();
        wideModelRate.reset();
        referenceRate.reset();
        modelRate.reset();
    }

    void agent(AudioFrame frame) {
        long started = timing.enabled() ? System.nanoTime() : 0;
        // 先凑齐 20 ms 再处理，可保留跨 WebSocket 消息的 16 kHz 样本对。
        for (byte[] data : agentAccumulator.append(frame.payload())) {
            byte[] narrow = agentRate.convert(data, modelSampleRate, 8000);
            byte[] wide = codec.pcmRate() == 16000 && modelSampleRate == 16000 ? data : null;
            send(frame.generation(), narrow, wide, mediaReceipt(frame.generation(), narrow, started, null));
        }
    }

    void speech(long generation, byte[] pcm, int sampleRate, long started) {
        byte[] converted = speechRate.convert(pcm, sampleRate, codec.pcmRate());
        for (byte[] next : outboundAccumulator.append(converted)) {
            byte[] narrow = codec.pcmRate() == 8000 ? next : referenceRate.convert(next, 16000, 8000);
            byte[] wide = codec.pcmRate() == 16000 ? next : null;
            send(generation, narrow, wide, mediaReceipt(generation, narrow, started, null));
        }
    }

    void send(long generation, byte[] narrow, byte[] wide, Runnable receipt) {
        boolean queued = narrow.length == 320 && (wide != null
                ? media.offerWide(generation, narrow, wide, receipt, false)
                : receipt == null ? media.offerPcm(generation, narrow) : media.offerPcm(generation, narrow, receipt));
        if (!queued) outboundQueueDrops.increment();
    }

    boolean model(long offeredGeneration, byte[] pcm, int sampleRate, Runnable transmitted, long receivedAt) {
        if (pcm == null || pcm.length != sampleRate / 25)
            throw new IllegalArgumentException("Model output must be one 20 ms PCM frame");
        byte[] pcm8k = modelRate.convert(pcm, sampleRate, 8000);
        Runnable delivered = transmitted instanceof SpeechBackend.TelephoneReceipt echo
                ? () -> echo.sent(pcm8k) : transmitted;
        Runnable receipt = mediaReceipt(offeredGeneration, pcm8k, receivedAt, delivered);
        boolean queued=codec.pcmRate()==16000 && sampleRate>=16000
                ? media.offerWide(offeredGeneration,pcm8k,wideModelRate.convert(pcm,sampleRate,16000),receipt,true)
                : media.offerModelPcm(offeredGeneration, pcm8k, receipt);
        if (queued) return true;
        modelRate.reset();
        wideModelRate.reset();
        outboundQueueDrops.increment();
        return false;
    }

    private Runnable mediaReceipt(long offeredGeneration, byte[] frame, long receivedAt, Runnable existing) {
        measureOutput(frame);
        if (trace.enabled() && firstAudio.get()<offeredGeneration && SessionMediaEvidence.hasSpeech(frame)) {
            var next=existing;
            existing=()->{
                if (firstAudio.getAndAccumulate(offeredGeneration,Math::max)<offeredGeneration)
                    trace.event("media","speech_tx","",java.util.Map.of("generation",offeredGeneration));
                if (next!=null) next.run();
            };
        }
        if (receivedAt == 0) {
            return existing;
        }
        long now = System.nanoTime();
        if ((lastDownlinkGeneration == offeredGeneration && now - lastDownlinkSample < 250_000_000L)
                || !SessionMediaEvidence.hasSpeech(frame)) {
            return existing;
        }
        lastDownlinkGeneration = offeredGeneration;
        lastDownlinkSample = now;
        timing.measure("downlink.prepare", offeredGeneration, receivedAt, now, true);
        var receipt=existing;
        return () -> {
            timing.elapsed("rtp.tx.queue", offeredGeneration, now, true);
            if (receipt != null) {
                receipt.run();
            }
        };
    }
}
