package com.remond.speechgateway.service;

import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.domain.SessionSnapshot;
import com.remond.speechgateway.domain.SessionState;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.DtmfPacket;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.UplinkDenoiser;
import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.DtmfEvent;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.protocol.SessionStartedEvent;
import com.remond.speechgateway.protocol.TranscriptEvent;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackend.FrameAdmission;
import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.support.CloseCompletion;
import com.remond.voice.trace.VoiceTrace;
import io.micrometer.core.instrument.Counter;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class GatewaySession implements AutoCloseable {

    private static final long MAX_GENERATION = 0xffff_ffffL;

    private final String id;
    private final String callId;
    private final String calledNumber;
    private final String remoteRtpAddress;
    private final VoiceTrace.Call timing;
    private long lastUplinkSample;
    private long lastDownlinkSample;
    private long lastDownlinkGeneration;
    private final Codec codec;
    private final int modelSampleRate;
    private final Instant createdAt = Instant.now();
    private final MediaSessionPort media;
    private final SessionMediaEvidence mediaEvidence;
    private final SpeechPipeline pipeline;
    private final Counter staleGenerationDrops;
    private final Counter outboundQueueDrops;
    private final AtomicLong generation = new AtomicLong(1);
    private final AtomicLong inputSequence = new AtomicLong();
    private final AtomicReference<AgentMediaConnection> connection = new AtomicReference<>();
    private final PcmFrameAccumulator agentAccumulator;
    private final PcmFrameAccumulator outboundAccumulator;
    private final Object generationLock = new Object();
    // null 走原语音链路，指向自己表示保持，指向对端表示双向桥接。
    private volatile GatewaySession diversion;
    private Long telephoneInputCutNanos;
    private final UplinkDenoiser denoiser;
    private volatile Long answeredAtNs;
    private final long epochOffsetNs = epochNanos() - System.nanoTime();
    private final CloseCompletion mediaClose = new CloseCompletion();
    private final CloseCompletion businessClose = new CloseCompletion();
    private SpeechBackend backend = SpeechBackend.IDLE;
    private volatile SessionState state = SessionState.INITIALIZING;

    GatewaySession(
            String id,
            String callId,
            String remoteRtpAddress,
            Codec codec,
            int modelSampleRate,
            int maximumBuffered8kBytes,
            MediaSessionPort media,
            SpeechPipeline pipeline,
            Counter staleGenerationDrops,
            Counter outboundQueueDrops) {
        this(id, callId, remoteRtpAddress, codec, modelSampleRate, maximumBuffered8kBytes, media, pipeline,
                null, null, staleGenerationDrops, outboundQueueDrops);
    }

    GatewaySession(
            String id,
            String callId,
            String remoteRtpAddress,
            Codec codec,
            int modelSampleRate,
            int maximumBuffered8kBytes,
            MediaSessionPort media,
            SpeechPipeline pipeline,
            TranslationLanguages languages,
            String calledNumber,
            Counter staleGenerationDrops,
            Counter outboundQueueDrops) {
        this(id, callId, remoteRtpAddress, codec, modelSampleRate, maximumBuffered8kBytes, media, pipeline,
                languages, calledNumber, staleGenerationDrops, outboundQueueDrops, VoiceTrace.NOOP, false);
    }

    GatewaySession(String id, String callId, String remoteRtpAddress, Codec codec, int modelSampleRate,
            int maximumBuffered8kBytes, MediaSessionPort media, SpeechPipeline pipeline, TranslationLanguages languages,
            String calledNumber, Counter staleGenerationDrops, Counter outboundQueueDrops, VoiceTrace.Call timing,
            boolean uplinkDenoise) {
        this(id, callId, remoteRtpAddress, codec, modelSampleRate, maximumBuffered8kBytes, media, pipeline,
                languages, calledNumber, staleGenerationDrops, outboundQueueDrops, timing, uplinkDenoise, null);
    }

    GatewaySession(String id, String callId, String remoteRtpAddress, Codec codec, int modelSampleRate,
            int maximumBuffered8kBytes, MediaSessionPort media, SpeechPipeline pipeline, TranslationLanguages languages,
            String calledNumber, Counter staleGenerationDrops, Counter outboundQueueDrops, VoiceTrace.Call timing,
            boolean uplinkDenoise, java.util.function.Function<SpeechBackend.Output, SpeechBackend> peer) {
        this(id,callId,remoteRtpAddress,codec,modelSampleRate,maximumBuffered8kBytes,media,pipeline,languages,
                calledNumber,staleGenerationDrops,outboundQueueDrops,timing,uplinkDenoise,peer,CallJournal.disabled());
    }

    GatewaySession(String id, String callId, String remoteRtpAddress, Codec codec, int modelSampleRate,
            int maximumBuffered8kBytes, MediaSessionPort media, SpeechPipeline pipeline, TranslationLanguages languages,
            String calledNumber, Counter staleGenerationDrops, Counter outboundQueueDrops, VoiceTrace.Call timing,
            boolean uplinkDenoise, java.util.function.Function<SpeechBackend.Output, SpeechBackend> peer, CallJournal journal) {
        mediaEvidence=journal.enabled() ? new SessionMediaEvidence(journal) : null;
        denoiser = uplinkDenoise || "9900".equals(calledNumber) || "9904".equals(calledNumber)
                ? new UplinkDenoiser(uplinkDenoise) : null;
        this.timing = timing;
        this.id = Objects.requireNonNull(id, "id");
        this.callId = callId == null ? "" : callId;
        this.calledNumber = calledNumber;
        this.remoteRtpAddress = Objects.requireNonNull(remoteRtpAddress, "remoteRtpAddress");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.modelSampleRate = modelSampleRate;
        this.media = Objects.requireNonNull(media, "media");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.staleGenerationDrops = staleGenerationDrops;
        this.outboundQueueDrops = outboundQueueDrops;
        int agentRateFactor = modelSampleRate / 8_000;
        this.agentAccumulator = new PcmFrameAccumulator(320 * agentRateFactor,
                maximumBuffered8kBytes * agentRateFactor);
        this.outboundAccumulator = new PcmFrameAccumulator(320, maximumBuffered8kBytes);
        boolean pipelineOpened = false;
        try {
            // RTP channel 在 SessionManager 构造本对象前已经就绪；先打开 provider，
            // 再挂媒体 listener，避免早到 RTP 在 provider.open 前泄出。
            pipeline.onSessionStarted(id, modelSampleRate);
            pipelineOpened = true;
            SpeechBackend.TracedOutput output = new SpeechBackend.TracedOutput() {
                @Override
                public CallJournal journal() { return journal; }

                @Override
                public VoiceTrace.Call timing() {
                    return timing;
                }

                @Override
                public void play(long generation, byte[] pcm, int sampleRate) {
                    queueSpeech(generation, pcm, sampleRate);
                }

                @Override
                public boolean offerModelAudio(long generation, byte[] pcm, int sampleRate, Runnable transmitted) {
                    return admitModelAudio(generation, pcm, sampleRate, transmitted) == FrameAdmission.QUEUED;
                }

                @Override
                public FrameAdmission admitModelAudio(long generation, byte[] pcm, int sampleRate, Runnable transmitted) {
                    return queueModelAudio(generation, pcm, sampleRate, transmitted,
                            timing.enabled() ? System.nanoTime() : 0);
                }

                @Override
                public boolean offerPlaybackCue(long generation, byte[] pcm, int sampleRate, Runnable transmitted) {
                    return queueModelAudio(generation, pcm, sampleRate, transmitted, 0) == FrameAdmission.QUEUED;
                }

                @Override
                public boolean hasQueuedModelAudio(long generation) {
                    return media.hasQueuedModelAudio(generation);
                }

                @Override
                public void transcript(long generation, String text) {
                    emitTranscript(generation, text);
                }

                @Override
                public long interrupt(String reason) {
                    synchronized (generationLock) {
                        return advanceGeneration(0, reason, false);
                    }
                }

                @Override
                public long interruptIfCurrent(long expected, String reason) {
                    synchronized (generationLock) {
                        return diversion == null && state == SessionState.ACTIVE && generation.get() == expected
                                ? advanceGeneration(0, reason, false) : 0;
                    }
                }
            };
            SpeechBackend opened = peer == null
                    ? pipeline.openBackend(id, modelSampleRate, languages, calledNumber, output) : peer.apply(output);
            if (opened != null) {
                backend = opened;
            }
            if ("9989".equals(calledNumber)) {
                media.protectG711Uplink();
                if (peer==null && denoiser==null && opened instanceof SpeechBackend.MeasuredInput input
                        && input.acceptsIdleBurst())
                    media.enableIdleRecovery(() -> state==SessionState.ACTIVE && diversion==null && connection.get()==null);
            }
            media.setPcmListener(this::onTelephonePcm);
            media.setDtmfListener(this::onDtmf);
            state = SessionState.ACTIVE;
        } catch (RuntimeException | Error error) {
            state = SessionState.CLOSED;
            if (mediaEvidence!=null) mediaEvidence.openFailed(media);
            if (pipelineOpened) {
                try {
                    backend.close();
                    pipeline.onSessionClosed(id);
                } catch (RuntimeException | Error closeError) {
                    error.addSuppressed(closeError);
                }
            }
            throw error;
        }
    }

    public String id() {
        return id;
    }

    public String callId() {
        return callId;
    }

    public String sdpAnswer() {
        return media.sdpAnswer();
    }

    public long receivedRtpPackets() {
        return media.receivedRtpPackets();
    }

    public boolean isActive() {
        return state == SessionState.ACTIVE;
    }

    public SpeechStatus speechStatus() {
        return speechStatus(connection.get() != null);
    }

    private SpeechStatus speechStatus(boolean attached) {
        return backend == SpeechBackend.IDLE && attached ? SpeechStatus.READY : backend.status();
    }

    public boolean hangupRequested() { return backend.hangupRequested(); }

    public boolean answered() {
        synchronized (generationLock) {
            return answeredAtNs != null && isActive();
        }
    }

    public long generation() {
        return generation.get();
    }

    public boolean attach(AgentMediaConnection candidate) {
        Objects.requireNonNull(candidate, "candidate");
        synchronized (generationLock) {
            if (diversion != null || state != SessionState.ACTIVE || !connection.compareAndSet(null, candidate)) {
                return false;
            }
            try {
                candidate.sendControl(new SessionStartedEvent(id, generation.get()));
                return true;
            } catch (RuntimeException | Error error) {
                detach(candidate);
                throw error;
            }
        }
    }

    public void detach(AgentMediaConnection candidate) {
        synchronized (generationLock) {
            if (connection.compareAndSet(candidate, null)) {
                agentAccumulator.clear();
            }
        }
    }

    public void acceptAgentAudio(AgentMediaConnection source, AudioFrame frame) {
        if (frame.type() != AudioFrame.TYPE_OUTPUT_AUDIO) {
            throw new IllegalArgumentException("Agent 只能发送 output_audio");
        }
        if (frame.sampleRate() != modelSampleRate) {
            throw new IllegalArgumentException("Agent 音频采样率必须等于会话 model sample rate");
        }

        synchronized (generationLock) {
            requireAttachedAgent(source);
            requireExternalPlaybackControl();
            if (state != SessionState.ACTIVE) {
                throw new IllegalStateException("语音会话已经关闭");
            }
            if (frame.generation() != generation.get()) {
                staleGenerationDrops.increment();
                throw new IllegalArgumentException("音频 generation 与当前会话不一致");
            }
            long receivedAt = timing.enabled() ? System.nanoTime() : 0;
            // Keep the 16 kHz sample pairs together when WebSocket messages split a frame.
            for (byte[] agentFrame : agentAccumulator.append(frame.payload())) {
                byte[] telephoneFrame = PcmResampler.convert(agentFrame, modelSampleRate, 8_000);
                Runnable receipt = mediaReceipt(frame.generation(), telephoneFrame, receivedAt, null);
                boolean queued = receipt == null ? media.offerPcm(frame.generation(), telephoneFrame)
                        : media.offerPcm(frame.generation(), telephoneFrame, receipt);
                if (!queued) {
                    outboundQueueDrops.increment();
                }
            }
        }
    }

    public long interrupt(long requestedGeneration, String reason) {
        return backend.interruptExternally(() -> {
            synchronized (generationLock) {
                requireExternalInterrupt();
                return advanceGeneration(requestedGeneration, reason, true);
            }
        });
    }

    public long interruptFromAgent(AgentMediaConnection source, long requestedGeneration, String reason) {
        return backend.interruptExternally(() -> {
            synchronized (generationLock) {
                requireAttachedAgent(source);
                requireExternalInterrupt();
                return advanceGeneration(requestedGeneration, reason, true);
            }
        });
    }

    private void requireAttachedAgent(AgentMediaConnection source) {
        if (source == null || connection.get() != source) {
            throw new IllegalStateException("Agent WebSocket 未绑定当前语音会话");
        }
    }

    private void requireExternalPlaybackControl() {
        if (diversion != null) {
            throw new PlaybackControlConflictException("direct_call_control");
        }
        if (!backend.allowsExternalPlaybackControl()) {
            throw new PlaybackControlConflictException("moss_playback_control_conflict");
        }
    }

    private void requireExternalInterrupt() {
        requireExternalPlaybackControl();
        String conflict = backend.externalInterruptConflict();
        if (conflict != null) {
            throw new PlaybackControlConflictException(conflict);
        }
    }

    private long advanceGeneration(long requestedGeneration, String reason, boolean cutTelephoneInput) {
        if (state != SessionState.ACTIVE) {
            throw new IllegalStateException("语音会话已经关闭");
        }
        String effectiveReason = reason == null || reason.isBlank() ? "interrupt" : reason;
        long current = generation.get();
        long next = requestedGeneration == 0 ? current + 1 : requestedGeneration;
        if (next > MAX_GENERATION || next != current + 1) {
            throw new IllegalArgumentException("generation 必须严格递增 1");
        }
        if (cutTelephoneInput) {
            long cutNanos = System.nanoTime();
            media.discardQueuedUplink();
            backend.discardTelephoneInputBefore(cutNanos);
            telephoneInputCutNanos = cutNanos;
        }
        generation.set(next);
        String phase = cutTelephoneInput ? "control.external_interrupt" : switch (effectiveReason) {
            case "caller speech" -> "control.speech_interrupt";
            case "streaming reply failed" -> "control.reply_failed";
            default -> "control.generation_changed";
        };
        timing.mark(phase, next);
        agentAccumulator.clear();
        outboundAccumulator.clear();
        media.advanceGeneration(next);
        pipeline.onInterrupt(id, next, effectiveReason);
        backend.interrupt(next);
        AgentMediaConnection attached = connection.get();
        if (attached != null) {
            attached.sendControl(new GenerationChangedEvent(id, next, effectiveReason));
        }
        return next;
    }

    public VoiceTrace.Call timing() {
        return timing;
    }

    public List<SpeechBackend.TranslationCaption> translationCaptions() {
        return backend.translationCaptions();
    }

    public List<SpeechBackend.LiveProbeEvent> liveProbeEvents() {
        return backend.liveProbeEvents();
    }

    public SessionSnapshot snapshot() {
        boolean attached = connection.get() != null;
        return new SessionSnapshot(
                id,
                callId,
                calledNumber,
                state.name().toLowerCase(),
                codec.name(),
                media.localRtpAddress(),
                remoteRtpAddress,
                modelSampleRate,
                generation.get(),
                attached,
                speechStatus(attached),
                createdAt);
    }

    private void queueSpeech(long offeredGeneration, byte[] pcm, int sampleRate) {
        long receivedAt = timing.enabled() ? System.nanoTime() : 0;
        synchronized (generationLock) {
            if (diversion != null || state != SessionState.ACTIVE || offeredGeneration != generation.get()) {
                return;
            }
            byte[] pcm8k = PcmResampler.convert(pcm, sampleRate, 8000);
            for (byte[] frame : outboundAccumulator.append(pcm8k)) {
                Runnable receipt = mediaReceipt(offeredGeneration, frame, receivedAt, null);
                boolean queued = receipt == null ? media.offerPcm(offeredGeneration, frame)
                        : media.offerPcm(offeredGeneration, frame, receipt);
                if (!queued) {
                    outboundQueueDrops.increment();
                }
            }
        }
    }

    private Runnable mediaReceipt(long offeredGeneration, byte[] frame, long receivedAt, Runnable existing) {
        if (receivedAt == 0) {
            return existing;
        }
        long now = System.nanoTime();
        if ((lastDownlinkGeneration == offeredGeneration && now - lastDownlinkSample < 250_000_000L)
                || !hasSpeech(frame)) {
            return existing;
        }
        lastDownlinkGeneration = offeredGeneration;
        lastDownlinkSample = now;
        timing.measure("downlink.prepare", offeredGeneration, receivedAt, now, true);
        return () -> {
            timing.elapsed("rtp.tx.queue", offeredGeneration, now, true);
            if (existing != null) {
                existing.run();
            }
        };
    }

    private static boolean hasSpeech(byte[] pcm) {
        for (int i = 0; i + 1 < pcm.length; i += 8) {
            if (Math.abs((short) ((pcm[i] & 255) | (pcm[i + 1] << 8))) >= 350) {
                return true;
            }
        }
        return false;
    }

    private FrameAdmission queueModelAudio(long offeredGeneration, byte[] pcm, int sampleRate, Runnable transmitted,
            long receivedAt) {
        synchronized (generationLock) {
            // 媒体关闭先于后端释放。以这次准入看到的状态为准，不用事后查询掩盖在通拒收。
            SessionState atAdmission = state;
            if (atAdmission == SessionState.CLOSED) return FrameAdmission.CLOSED;
            if (diversion != null || atAdmission != SessionState.ACTIVE || offeredGeneration != generation.get()) {
                return FrameAdmission.REJECTED;
            }
            byte[] pcm8k = PcmResampler.convert(pcm, sampleRate, 8000);
            if (pcm8k.length != 320) {
                throw new IllegalArgumentException("Model output must be one 20 ms PCM frame");
            }
            Runnable receipt = mediaReceipt(offeredGeneration, pcm8k, receivedAt, transmitted);
            boolean queued=media.offerModelPcm(offeredGeneration, pcm8k, receipt);
            if (mediaEvidence!=null) mediaEvidence.modelFrame(queued);
            if (queued) return FrameAdmission.QUEUED;
            outboundQueueDrops.increment();
            return FrameAdmission.REJECTED;
        }
    }

    private void emitTranscript(long offeredGeneration, String text) {
        synchronized (generationLock) {
            AgentMediaConnection attached = connection.get();
            if (diversion == null && state == SessionState.ACTIVE && offeredGeneration == generation.get() && attached != null) {
                attached.sendControl(new TranscriptEvent(id, offeredGeneration, text));
            }
        }
    }

    // Caller holds generationLock. ASR playback changes do not cut telephone input.
    private boolean acceptsTelephone(PcmPacket packet) {
        return diversion == null && state == SessionState.ACTIVE &&
                (telephoneInputCutNanos == null || packet.timestampNs() - telephoneInputCutNanos >= 0);
    }

    /** 呼叫控制在切换两侧时分别持锁。第二侧接通之前，第一侧仍然静音。 */
    public void hold() {
        backend.interruptExternally(() -> {
            synchronized (generationLock) {
                requireExternalInterrupt();
                if (connection.get() != null) {
                    throw new IllegalStateException("Expected answered call without external agent");
                }
                long next = advanceGeneration(0, "direct hold", true);
                diversion = this;
                return next;
            }
        });
    }

    public void bridgeTo(GatewaySession peer) {
        Objects.requireNonNull(peer);
        synchronized (generationLock) {
            if (diversion != this || !isActive() || peer == this || !peer.isActive()) {
                throw new IllegalStateException("Bridge requires a held call");
            }
            telephoneInputCutNanos = System.nanoTime();
            media.discardQueuedUplink();
            diversion = peer;
        }
    }

    public void resume() {
        backend.interruptExternally(() -> {
            synchronized (generationLock) {
                if (diversion == null) throw new IllegalStateException("Call is not held");
                long next = advanceGeneration(0, "direct resume", true);
                backend.resumedAfterHold();
                diversion = null;
                return next;
            }
        });
    }

    private void acceptBridge(GatewaySession source, PcmPacket packet) {
        synchronized (generationLock) {
            if (diversion != source || source.diversion != this || !isActive() || !source.isActive()
                    || packet.timestampNs() < telephoneInputCutNanos || packet.sampleRate() != 8000) return;
            byte[] frame = packet.pcm16le();
            if (frame.length != 320 || !media.offerPcm(generation.get(), frame)) {
                outboundQueueDrops.increment();
            }
        }
    }

    private void onTelephonePcm(PcmPacket captured) {
        // 不嵌套两端的锁。对端在自己的锁下复核双向关系与切换时间。
        GatewaySession peer = diversion;
        if (peer != null) {
            if (peer != this) peer.acceptBridge(this, captured);
            return;
        }
        PcmPacket telephonePacket = captured;
        long callback = timing.enabled() ? System.nanoTime() : 0;
        if (denoiser != null) {
            Long inputCut;
            synchronized (generationLock) {
                if (!acceptsTelephone(telephonePacket)) return;
                inputCut = telephoneInputCutNanos;
            }
            telephonePacket = denoiser.apply(telephonePacket, answeredAtNs != null
                    && telephonePacket.timestampNs() - answeredAtNs >= 0, inputCut);
        }
        synchronized (generationLock) {
            if (!acceptsTelephone(telephonePacket)) return;
            boolean sampled = callback != 0 && (lastUplinkSample == 0 || callback - lastUplinkSample >= 250_000_000L)
                    && hasSpeech(captured.pcm16le());
            if (sampled) {
                lastUplinkSample = callback;
                timing.measure("uplink.media_callback", generation.get(), telephonePacket.timestampNs(), callback, true);
            }
            byte[] modelPcm = PcmResampler.convert(telephonePacket.pcm16le(), 8000, modelSampleRate);
            PcmPacket modelPacket = new PcmPacket(modelPcm, modelSampleRate,
                    epochOffsetNs + captured.timestampNs(), captured.mediaCycle());
            long currentGeneration = generation.get();
            // 与 interrupt 在同一个会话锁上线性化：generation_changed 发出后
            // 不会再向 provider 或 Agent 投递旧 generation 的音频。
            pipeline.onAudio(id, currentGeneration, modelPacket);
            PcmPacket input = backend.usesTelephonePcm() ? telephonePacket : modelPacket;
            if (backend instanceof SpeechBackend.MeasuredInput measured) {
                boolean accepted = measured.offerInput(currentGeneration, input);
                if (mediaEvidence!=null) mediaEvidence.uplinkFrame(accepted);
                if (sampled) timing.elapsed("uplink.backend_enqueue", currentGeneration, callback, accepted);
            } else {
                backend.accept(currentGeneration, input);
            }
            currentGeneration = generation.get();

            AgentMediaConnection attached = connection.get();
            if (attached != null) {
                long sequence = inputSequence.getAndUpdate(value -> value == MAX_GENERATION ? 0 : value + 1);
                attached.sendAudio(new AudioFrame(
                        AudioFrame.TYPE_INPUT_AUDIO,
                        currentGeneration,
                        sequence,
                        modelPacket.timestampNs(),
                        modelSampleRate,
                        modelPcm));
            }
        }
    }

    public void onSipAnswered(boolean idleKeepalive) {
        long ackNs = System.nanoTime();
        timing.mark("sip.ack", 0);
        media.dispatchSipAnswer(() -> {
            synchronized (generationLock) {
                if (state == SessionState.ACTIVE) {
                    if (idleKeepalive) {
                        media.enableIdleKeepalive();
                    }
                    if (answeredAtNs == null) answeredAtNs = ackNs;
                    backend.answered();
                }
            }
        });
    }

    private void onDtmf(DtmfPacket packet) {
        synchronized (generationLock) {
            if (diversion == this && state == SessionState.ACTIVE && "*".equals(packet.digit())) {
                backend.heldDtmf(packet.digit());
                return;
            }
            if (diversion != null || state != SessionState.ACTIVE) {
                return;
            }
            backend.dtmf(packet.digit());
            AgentMediaConnection attached = connection.get();
            if (attached != null) {
                attached.sendControl(new DtmfEvent(
                        id,
                        generation.get(),
                        packet.digit(),
                        packet.durationMs()));
            }
        }
    }

    void closeMedia() {
        if (!mediaClose.tryBegin()) {
            mediaClose.awaitUnlessOwner();
            return;
        }
        state = SessionState.CLOSED;
        Throwable failure = null;
        try {
            if (mediaEvidence!=null) mediaEvidence.capture(media);
            media.close();
        } catch (RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            if (denoiser != null) {
                media.callbacksStopped().whenComplete((ignored, error) -> denoiser.close(timing));
            }
            mediaClose.complete(failure);
        }
    }

    CompletionStage<Void> callbacksStopped() {
        return media.callbacksStopped();
    }

    void closeBusiness() {
        if (!businessClose.tryBegin()) {
            businessClose.awaitUnlessOwner();
            return;
        }

        Throwable failure = null;
        try {
            AgentMediaConnection attached;
            synchronized (generationLock) {
                agentAccumulator.clear();
                outboundAccumulator.clear();
                attached = connection.getAndSet(null);
            }
            CleanupAccumulator cleanup = new CleanupAccumulator();
            if (mediaEvidence!=null) mediaEvidence.publish();
            cleanup.attempt(backend::close);
            if (attached != null) {
                cleanup.attempt(() -> attached.close("session closed"));
            }
            cleanup.attempt(() -> pipeline.onSessionClosed(id));
            cleanup.rethrowIfFailed();
        } catch (RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            businessClose.complete(failure);
        }
    }

    @Override
    public void close() {
        CleanupAccumulator cleanup = new CleanupAccumulator();
        cleanup.attempt(this::closeMedia);
        cleanup.attempt(this::closeBusiness);
        cleanup.rethrowIfFailed();
    }

    private static long epochNanos() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }
}
