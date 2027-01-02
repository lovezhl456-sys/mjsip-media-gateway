package com.remond.speechgateway.service;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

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
import com.remond.speechgateway.media.signal.StreamingResampler;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.DtmfEvent;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.protocol.SessionStartedEvent;
import com.remond.speechgateway.protocol.TranscriptEvent;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackend.FrameAdmission;
import com.remond.speechgateway.service.ControlFailure.Step;
import com.remond.speechgateway.service.ControlFailure.Recovery;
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

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(GatewaySession.class);
    private static final long MAX_GENERATION = 0xffff_ffffL;

    private final String id;
    private final String callId;
    private final String calledNumber;
    private volatile String remoteRtpAddress;
    private volatile boolean remoteHold;
    private volatile long refreshRejected,dtmfReceived;
    private final VoiceTrace.Call timing;
    private long lastUplinkSample;
    private final Codec codec;
    private final int modelSampleRate;
    private final Instant createdAt = Instant.now();
    private final MediaSessionPort media;
    private final SessionMediaEvidence mediaEvidence;
    private final SpeechPipeline pipeline;
    private final Counter staleGenerationDrops;
    private final SessionDownlink downlink;
    private final AtomicLong generation = new AtomicLong(1);
    private final AtomicLong inputSequence = new AtomicLong();
    private final AtomicReference<AgentMediaConnection> connection = new AtomicReference<>();
    public java.util.Map<String,Long> acousticMetrics() {
        if(denoiser==null) return backend.acousticMetrics();
        var data=new java.util.LinkedHashMap<>(backend.acousticMetrics());
        denoiser.metrics(data);
        return java.util.Map.copyOf(data);
    }

    public java.util.Map<String,Long> audioMetrics() {
        var data=new java.util.LinkedHashMap<>(media.audioMetrics());
        if(refreshRejected>0 || data.containsKey("mediaRefreshes")) data.put("mediaRefreshRejected",refreshRejected);
        if(dtmfReceived>0) data.put("dtmfReceived",dtmfReceived);
        downlink.metrics(data);
        return java.util.Map.copyOf(data);
    }

    private final StreamingResampler inputRate = new StreamingResampler();
    private final Object generationLock = new Object();
    // null 走原语音链路，指向自己表示保持，指向对端表示双向桥接。
    private volatile GatewaySession diversion;
    private volatile CallTrace.Leg trace = CallTrace.Leg.OFF;
    private volatile boolean operable;
    private volatile String bridgeId = "";
    // 在两腿都绑定之前就记住归属，避免失败回退时误恢复其他控制方的保持。
    private String bridgeClaim = "";
    private final java.util.concurrent.atomic.AtomicBoolean transmitted = new java.util.concurrent.atomic.AtomicBoolean();

    GatewaySession observe(CallTrace.Leg leg, boolean allowed) {
        trace=leg;
        downlink.observe(leg);
        pipeline.observe(id, leg);
        operable=allowed;
        return this;
    }
    public CallTrace.Leg trace() { return trace; }
    public boolean operable() { return operable && answered() && isActive() && !hangupRequested(); }
    public String bridgeId() { return bridgeId; }
    private volatile boolean muteInput, muteOutput, ending;
    private volatile long inputMuteCut=Long.MIN_VALUE;
    private long revision;
    private enum HoldOwner { TRANSFER, OPERATOR, PLAYBACK, BRIDGE }
    public enum PlayMode { REPLACE, IF_IDLE, ENQUEUE }
    public enum PlayChange { STOP, PAUSE, RESUME }
    public enum Direction { INPUT, OUTPUT }
    private HoldOwner owner = HoldOwner.TRANSFER;
    private volatile PromptPlayback playback;
    private final java.util.ArrayDeque<PromptPlayback> prompts=new java.util.ArrayDeque<>();
    private void revokePrompts() {
        if (playback!=null) playback.mark("revoked",generation());
        playback=null;
        while (!prompts.isEmpty()) prompts.remove().mark("revoked",generation());
    }
    public record Controls(long revision,long generation,String mode,String bridgeId,boolean muteInput,boolean muteOutput,
                           String playId,String clip,int positionMs,boolean paused,int waiting,long received) {}

    public Controls controls() { return controls(receivedRtpPackets()); }

    public Controls controls(long received) {
        synchronized (generationLock) {
            return new Controls(revision,generation(),ending?"ending":diversion==null?"active":
                    diversion!=this?"bridged":playback!=null?"playing":owner == HoldOwner.TRANSFER?"transferring":"held",
                    bridgeId,muteInput,muteOutput,playback==null?"":playback.id,playback==null?"":playback.clip,
                    playback==null?0:playback.positionMs(),playback!=null && playback.paused,prompts.size(),received);
        }
    }

    public void check(long version,long gen) {
        synchronized (generationLock) {
            if (!operable() || ending || revision!=version || generation()!=gen)
                throw new IllegalStateException("通话状态已经变化");
        }
    }

    public void endCall() {
        synchronized (generationLock) {
            if (ending || !isActive()) return;
            ending=true;
            revokePrompts();
            diversion=this;
            revision++;
            advanceGeneration(0,"operator hangup",true);
        }
    }

    public void mute(long version, long gen, Direction direction, boolean value) {
        boolean input = Objects.requireNonNull(direction) == Direction.INPUT;
        GatewaySession other;
        synchronized (generationLock) {
            check(version, gen);
            if ((input ? muteInput : muteOutput) == value) return;
            if (diversion == this || connection.get() != null) throw new IllegalStateException("当前没有该媒体方向");
            other = diversion;
            if (!input && other == null) requireExternalInterrupt();
            revision++;
            try {
                applyMute(input, value, other == null);
            } catch (RuntimeException | LinkageError failed) {
                var step = input ? Step.INPUT : Step.OUTPUT;
                try {
                    applyMute(input, !value, other == null);
                } catch (RuntimeException | LinkageError recovery) {
                    throw terminate(step, failed, recovery);
                }
                throw failure(step, Recovery.RESTORED, failed);
            }
            trace.event("mute", value ? "muted" : "unmuted", "",
                    java.util.Map.of("direction", input ? "input" : "output"));
        }
        if (input && value && other != null) other.cutBridge(this);
    }

    private void applyMute(boolean input, boolean value, boolean local) {
        if (input) {
            inputMuteCut = System.nanoTime();
            muteInput = value;
            media.discardQueuedUplink();
            pipeline.discardInput(id);
            backend.discardTelephoneInputBefore(inputMuteCut);
            return;
        }
        muteOutput = value;
        advanceGeneration(0, "operator mute", false);
        if (local) {
            if (value) backend.controlSuspended();
            else backend.resumedAfterHold();
        }
    }

    private void cutBridge(GatewaySession source) {
        synchronized (generationLock) {
            if (diversion==source && isActive()) advanceGeneration(0,"bridge mute",false);
        }
    }

    public void play(long version, long gen, String playId, String clip, byte[] pcm, PlayMode mode) {
        Objects.requireNonNull(mode);
        synchronized (generationLock) {
            check(version,gen);
            if (muteOutput) throw new IllegalStateException("播放方向已静音");
            if (playback!=null) {
                if (mode == PlayMode.ENQUEUE) {
                    if (prompts.size()>=3) throw new IllegalStateException("提示队列已满");
                    var pending=new PromptPlayback(playId,clip,pcm,trace);
                    prompts.add(pending);
                    pending.mark("queued",gen);
                    revision++;
                    return;
                }
                if (mode != PlayMode.REPLACE) throw new IllegalStateException("已有播放");
                advancePlayback(Step.REPLACE, "operator replace");
                revokePrompts();
                playback=new PromptPlayback(playId,clip,pcm,trace);
                playback.mark("queued",generation());
                revision++;
                return;
            }
        }
        controlledHold(version, gen, HoldOwner.PLAYBACK, "", new PromptPlayback(playId, clip, pcm, trace));
    }

    private void advancePlayback(Step step, String reason) {
        try { advanceGeneration(0, reason, true); }
        catch (RuntimeException | LinkageError failure) { throw recover(step, failure); }
    }

    public void changePlay(long version, long gen, String playId, PlayChange operation) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(playId);
        if (operation == PlayChange.STOP) {
            resume(null, HoldOwner.PLAYBACK, version, gen, playId);
            return;
        }
        synchronized (generationLock) {
            check(version,gen);
            if (playback==null || !playback.id.equals(playId)) throw new IllegalStateException("播放已失效");
            boolean pause = operation == PlayChange.PAUSE;
            if (playback.paused == pause) throw new IllegalStateException("播放状态已经变化");
            advancePlayback(Step.PAUSE, "operator playback");
            playback.pause(pause, generation());
            revision++;
        }
    }

    public boolean pumpPrompt() {
        synchronized (generationLock) {
            if (outputRoute(state) != OutputRoute.PROMPT) return false;
            String done;
            try { done = playback.pump(media, generation()); }
            catch (RuntimeException | LinkageError failure) { throw recover(Step.PUMP, failure); }
            if (done==null) return true;
            playback.mark(done,generation());
            playback=null;
            if ("completed".equals(done) && !prompts.isEmpty()) {
                playback=prompts.remove();
                playback.mark("started",generation());
                revision++;
                return true;
            }
            revokePrompts();
        }
        resume(null, HoldOwner.PLAYBACK, -1, -1, null);
        return false;
    }

    public boolean ownsBridge(String link) {
        synchronized (generationLock) {
            return !bridgeClaim.isEmpty() && bridgeClaim.equals(link);
        }
    }
    public void resumeOperator(long version, long gen) {
        resume(null, HoldOwner.OPERATOR, version, gen, null);
    }

    private Long telephoneInputCutNanos;
    private final UplinkDenoiser denoiser;
    private volatile Long answeredAtNs;
    private final long epochOffsetNs = epochNanos() - System.nanoTime();
    private final CloseCompletion mediaClose = new CloseCompletion();
    private final CloseCompletion businessClose = new CloseCompletion();
    private volatile SpeechBackend backend = SpeechBackend.IDLE;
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
        downlink = new SessionDownlink(media, codec, modelSampleRate, maximumBuffered8kBytes, outboundQueueDrops, timing);
        boolean pipelineOpened = false;
        try {
            // RTP channel 在 SessionManager 构造本对象前已经就绪；先打开 provider，
            // 再挂媒体 listener，避免早到 RTP 在 provider.open 前泄出。
            pipeline.onSessionStarted(id, modelSampleRate);
            pipelineOpened = true;
            SpeechBackend.TracedOutput output = new SpeechBackend.TracedOutput() {
                @Override public com.remond.speechgateway.media.dsp.AcousticProcessor.Mode frontend() {
                    return media.frontend();
                }
                @Override
                public CallJournal journal() { return journal; }

                @Override public void scene(String event,String scene,long ref,long generation) {
                    trace.event("playbook",event.startsWith("key_")?"menu_choice":event,"",java.util.Map.of("scene",scene,"reference",ref,"generation",generation));
                }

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
            if (mediaEvidence != null) observeSafely("open", () -> mediaEvidence.openFailed(media));
            if (pipelineOpened) {
                try {
                    var rollback = new CleanupAccumulator();
                    rollback.attempt(backend::close);
                    rollback.attempt(() -> pipeline.onSessionClosed(id));
                    rollback.rethrowIfFailed();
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

    public void rejectedRefresh() {refreshRejected++;}

    public boolean refreshMedia(com.remond.speechgateway.media.rtp.RtpEndpoint endpoint) {
        synchronized(generationLock) {
            if(state!=SessionState.ACTIVE || ending || generation.get()>=MAX_GENERATION) return false;
            if(!media.refreshRtp(endpoint,() -> {
                advanceGeneration(0,"sip media refresh",true);
                inputMuteCut=System.nanoTime();
                revision++;
            })) return false;
            remoteRtpAddress=endpoint.peer();
            // 不让对端的保持音乐启动新一轮 AI。收发许可仍由协商方向独立约束。
            remoteHold=!endpoint.direction().send;
            trace.event("media","refresh","",java.util.Map.of("direction",endpoint.direction().attribute,
                    "packetMs",endpoint.packetMs(),"generation",generation()));
            return true;
        }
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

    public boolean hangupRequested() { return ending || backend.hangupRequested(); }

    public boolean answered() {
        synchronized (generationLock) {
            return answeredAtNs != null && isActive();
        }
    }

    public long generation() {
        return generation.get();
    }

    public boolean muted() { return muteInput || muteOutput; }

    public boolean attach(AgentMediaConnection candidate) {
        Objects.requireNonNull(candidate, "candidate");
        synchronized (generationLock) {
            if (muted() || diversion != null || state != SessionState.ACTIVE || !connection.compareAndSet(null, candidate)) {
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
                downlink.detachAgent();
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
            if (muteOutput) throw new IllegalStateException("播放方向已静音");
            requireExternalPlaybackControl();
            var route = outputRoute(state);
            if (route != OutputRoute.ORIGINAL) throw new IllegalStateException("当前通话不接受外部音频");
            if (!route.accepts(OutputRoute.ORIGINAL, generation(), frame.generation())) {
                staleGenerationDrops.increment();
                throw new IllegalArgumentException("音频 generation 与当前会话不一致");
            }
            downlink.agent(frame);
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
        if (diversion != null) throw new PlaybackControlConflictException("direct_call_control");
        requireBackendInterrupt();
    }

    private void requireBackendInterrupt() {
        if (!backend.allowsExternalPlaybackControl())
            throw new PlaybackControlConflictException("moss_playback_control_conflict");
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
        if (trace.enabled()) trace.event("media","generation","",java.util.Map.of("generation",next));
        String phase = cutTelephoneInput ? "control.external_interrupt" : switch (effectiveReason) {
            case "caller speech" -> "control.speech_interrupt";
            case "streaming reply failed" -> "control.reply_failed";
            default -> "control.generation_changed";
        };
        timing.mark(phase, next);
        downlink.reset();
        if (cutTelephoneInput) inputRate.reset();
        media.advanceGeneration(next);
        pipeline.onInterrupt(id, next, effectiveReason, cutTelephoneInput);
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

    // 发送权和代次在同一临界区确认。先读一次会话状态，以区分释放后的关闭与在通拒收。
    private OutputRoute outputRoute(SessionState atAdmission) {
        var target = diversion;
        return OutputRoute.select(atAdmission, ending, muteOutput, target != null, target == this, playback != null);
    }

    private void queueSpeech(long offeredGeneration, byte[] pcm, int sampleRate) {
        long receivedAt = timing.enabled() ? System.nanoTime() : 0;
        synchronized (generationLock) {
            if (!outputRoute(state).accepts(OutputRoute.ORIGINAL, generation(), offeredGeneration)) {
                return;
            }
            downlink.speech(offeredGeneration, pcm, sampleRate, receivedAt);
        }
    }

    private FrameAdmission queueModelAudio(long offeredGeneration, byte[] pcm, int sampleRate, Runnable transmitted,
            long receivedAt) {
        synchronized (generationLock) {
            // 媒体关闭先于后端释放。以这次准入看到的状态为准，不用事后查询掩盖在通拒收。
            SessionState atAdmission = state;
            if (atAdmission == SessionState.CLOSED) return FrameAdmission.CLOSED;
            if (!outputRoute(atAdmission).accepts(OutputRoute.ORIGINAL, generation(), offeredGeneration)) {
                return FrameAdmission.REJECTED;
            }
            boolean queued = downlink.model(offeredGeneration, pcm, sampleRate, transmitted, receivedAt);
            if (mediaEvidence != null) mediaEvidence.modelFrame(queued);
            return queued ? FrameAdmission.QUEUED : FrameAdmission.REJECTED;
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
        return !muteInput && packet.timestampNs()>=inputMuteCut && diversion == null && state == SessionState.ACTIVE &&
                (telephoneInputCutNanos == null || packet.timestampNs() - telephoneInputCutNanos >= 0);
    }

    /** 呼叫控制在切换两侧时分别持锁。第二侧接通之前，第一侧仍然静音。 */
    public void hold() { controlledHold(-1, -1, HoldOwner.TRANSFER, ""); }

    public void reserveBridge(long version, long gen, String link) {
        if (link == null || link.isBlank()) throw new IllegalArgumentException("缺少桥接编号");
        controlledHold(version, gen, HoldOwner.BRIDGE, link);
    }

    public void holdOperator(long version, long gen) {
        controlledHold(version, gen, HoldOwner.OPERATOR, "");
    }

    private void controlledHold(long version, long gen, HoldOwner purpose, String claim) {
        controlledHold(version, gen, purpose, claim, null);
    }

    private void controlledHold(long version, long gen, HoldOwner purpose, String claim, PromptPlayback prompt) {
        changeRoute(change -> {
            if (version >= 0) check(version, gen);
            if (ending || muted()) throw new IllegalStateException("请先解除静音");
            if (purpose == HoldOwner.OPERATOR && owner == purpose && diversion == this) return;
            boolean preempt = playback != null && purpose != HoldOwner.PLAYBACK;
            if (preempt) requireBackendInterrupt(); else requireExternalInterrupt();
            if (connection.get() != null || !isActive()) throw new IllegalStateException("当前无法保持");

            change.step = Step.ADVANCE;
            if (preempt) revokePrompts();
            diversion = this;
            long next = advanceGeneration(0, "direct hold", true);
            change.step = Step.SUSPEND;
            backend.controlSuspended();
            if (ending || !isActive()) throw new IllegalStateException("通话已结束");
            owner = purpose;
            bridgeClaim = claim;
            revision++;
            trace.event("session", "held", "", java.util.Map.of("generation", next));
            if (prompt != null) {
                playback = prompt;
                playback.mark("queued", next);
                revision++;
            }
        });
    }

    private static final class RouteChange {
        Step step = Step.ENTER;
        long revision = -1;
        boolean entered;
    }

    /** 外部语音适配器先取得自己的播放锁，再进入本腿锁。验证失败时仍保留原来的控制方。 */
    private void changeRoute(java.util.function.Consumer<RouteChange> operation) {
        var change = new RouteChange();
        try {
            backend.interruptExternally(() -> {
                synchronized (generationLock) {
                    if (change.entered) throw new IllegalStateException("控制回调只能进入一次");
                    change.entered = true;
                    change.step = Step.CHECK;
                    try {
                        operation.accept(change);
                    } catch (RuntimeException | LinkageError failure) {
                        if (change.step == Step.CHECK) throw failure;
                        throw recover(change.step, failure);
                    }
                    change.revision = revision;
                    if (change.step != Step.CHECK) change.step = Step.LEAVE;
                    return generation();
                }
            });
            if (!change.entered) throw new IllegalStateException("control callback missing");
        } catch (ControlFailure classified) {
            throw classified;
        } catch (RuntimeException | LinkageError failure) {
            if (change.step == Step.CHECK) throw failure;
            synchronized (generationLock) {
                if (!change.entered) throw failure(Step.ENTER, Recovery.UNCHANGED, failure);
                if (change.revision != revision) throw failure(Step.LEAVE, Recovery.SUPERSEDED, failure);
                throw recover(change.step, failure);
            }
        }
    }

    // 只能向前换代。旧回执、等待提示和切换前录入的电话帧均不能进入恢复后的通话。
    private ControlFailure recover(Step step, Throwable cause) {
        if (ending || !isActive()) return failure(step, Recovery.ENDING, cause);
        revision++;
        diversion = this;
        bridgeId = bridgeClaim = "";
        muteInput = muteOutput = false;
        try {
            revokePrompts();
            advanceGeneration(0, "control recovery", true);
            backend.resumedAfterHold();
            diversion = null;
            return failure(step, Recovery.RESTORED, cause);
        } catch (RuntimeException | LinkageError recovery) {
            return terminate(step, cause, recovery);
        }
    }

    private ControlFailure terminate(Step step, Throwable cause, Throwable recovery) {
        if (cause != recovery) cause.addSuppressed(recovery);
        ending = true;
        diversion = this;
        observeSafely("prompt", this::revokePrompts);
        revision++;
        return failure(step, Recovery.ENDING, cause);
    }

    private ControlFailure failure(Step step, Recovery outcome, Throwable cause) {
        var error = new ControlFailure(step, outcome, cause);
        LOGGER.warn("root={} leg={} stage={} recovery={} generation={} cause={} suppressed={}",
                trace.rootId(), trace.name(), error.step(), error.recovery(), generation(),
                cause.getClass().getSimpleName(), cause.getSuppressed().length);
        observeSafely("control", () -> trace.event("session", "control_failed", "", java.util.Map.of(
                "step", error.step(), "recovery", error.recovery(), "generation", generation())));
        return error;
    }

    public void bridgeTo(GatewaySession peer) { bridgeTo(peer,""); }

    public void bridgeTo(GatewaySession peer,String link) {
        Objects.requireNonNull(peer);
        synchronized (generationLock) {
            if (diversion != this || !isActive() || peer == this || !peer.isActive()
                    || (!bridgeClaim.isEmpty() && !bridgeClaim.equals(link))) {
                throw new IllegalStateException("Bridge requires a held call");
            }
            telephoneInputCutNanos = System.nanoTime();
            media.discardQueuedUplink();
            revision++;
            bridgeId=link;
            transmitted.set(false);
            diversion = peer;
            trace.event("bridge","bound",link,java.util.Map.of("peer",peer.trace.rootId(),"other",peer.trace.name(),"generation",generation()));
        }
    }

    public void resume() { resume(null, null, -1, -1, null); }

    public void resumeBridge(String link) {
        if (ownsBridge(link)) resume(link, null, -1, -1, null);
    }

    private void resume(String link, HoldOwner expected, long version, long gen, String playId) {
        changeRoute(change -> {
            if (version >= 0) check(version, gen);
            if (link != null && !bridgeClaim.equals(link)) return;
            if (diversion == null || ending) throw new IllegalStateException("当前没有保持");
            if (expected != null && owner != expected) throw new IllegalStateException("当前保持属于其他控制方");
            if (playId != null && (playback == null || !playback.id.equals(playId)))
                throw new IllegalStateException("播放已失效");

            change.step = Step.ADVANCE;
            if (playId != null) {
                playback.mark("stopped", gen);
                playback = null;
            }
            revokePrompts();
            revision++;
            long next = advanceGeneration(0, "direct resume", true);
            change.step = Step.RESUME;
            backend.resumedAfterHold();
            if (ending || !isActive()) throw new IllegalStateException("通话已结束");
            muteInput = muteOutput = false;
            diversion = null;
            trace.event("bridge", "resumed", bridgeId, java.util.Map.of("generation", next));
            bridgeId = bridgeClaim = "";
        });
    }

    private void acceptBridge(GatewaySession source, PcmPacket packet) {
        synchronized (generationLock) {
            if (outputRoute(state) != OutputRoute.BRIDGE || source.muteInput || packet.timestampNs()<source.inputMuteCut
                    || diversion != source || source.diversion != this || !source.isActive()
                    || packet.timestampNs() < telephoneInputCutNanos || packet.sampleRate() != 8000) return;
            byte[] frame = packet.pcm16le();
            String link=bridgeId;
            long gen=generation.get();
            Runnable receipt=!trace.enabled() || transmitted.get()?null:()-> {
                if (generation.get()==gen && link.equals(bridgeId) && transmitted.compareAndSet(false,true))
                    trace.event("bridge","first_tx",link,java.util.Map.of("generation",gen));
            };
            byte[] wide=codec.pcmRate()==16000?packet.wide16():null;
            downlink.send(gen, frame, wide, receipt);
        }
    }

    private void onTelephonePcm(PcmPacket captured) {
        // 不嵌套两端的锁。对端在自己的锁下复核双向关系与切换时间。
        if (remoteHold || muteInput || captured.timestampNs()<inputMuteCut) return;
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
                    && SessionMediaEvidence.hasSpeech(captured.pcm16le());
            if (sampled) {
                lastUplinkSample = callback;
                timing.measure("uplink.media_callback", generation.get(), telephonePacket.timestampNs(), callback, true);
            }
            byte[] wide = telephonePacket.wide16();
            byte[] modelPcm = wide!=null && modelSampleRate==16000 ? wide :
                    inputRate.convert(telephonePacket.pcm16le(), 8000, modelSampleRate);
            PcmPacket modelPacket = new PcmPacket(modelPcm, modelSampleRate,
                    epochOffsetNs + captured.timestampNs(), captured.mediaCycle(),telephonePacket.context());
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
                    if (answeredAtNs == null) {
                        answeredAtNs = ackNs;
                        trace.event("session","answered","",java.util.Map.of("generation",generation()));
                    }
                    backend.answered();
                }
            }
        });
    }

    private void onDtmf(DtmfPacket packet) {
        synchronized (generationLock) {
            if(remoteHold) return;
            if (diversion == this && state == SessionState.ACTIVE && "*".equals(packet.digit())) {
                backend.heldDtmf(packet.digit());
                return;
            }
            if (diversion != null || state != SessionState.ACTIVE) {
                return;
            }
            dtmfReceived++;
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

    private void observeSafely(String stage, Runnable read) {
        try {
            read.run();
        } catch (RuntimeException unavailable) {
            LOGGER.warn("通话诊断缺失 root={} leg={} phase={} cause={}", trace.rootId(), trace.name(),
                    stage, unavailable.getClass().getSimpleName());
        }
    }

    void mediaCleanupFinished(boolean released) {
        if (trace.enabled()) observeSafely("capacity", () -> trace.event("session",
                released ? "media_released" : "media_quarantined", "", java.util.Map.of("generation", generation())));
    }

    private void collectClosingEvidence() {
        if (trace.enabled()) {
            observeSafely("quality", () -> trace.event("buffer", "quality", "",
                    java.util.Map.of("audio", audioMetrics(), "acoustic", acousticMetrics())));
            observeSafely("closing", () -> trace.event("session", "closing", bridgeId,
                    java.util.Map.of("received", receivedRtpPackets(), "generation", generation())));
            var current = playback;
            if (current != null) observeSafely("prompt", () -> current.mark("revoked", generation()));
        }
        if (mediaEvidence != null) {
            observeSafely("audio", () -> mediaEvidence.audio(audioMetrics(), acousticMetrics()));
            observeSafely("capture", () -> mediaEvidence.capture(media));
        }
    }

    void closeMedia() {
        if (!mediaClose.tryBegin()) {
            mediaClose.awaitUnlessOwner();
            return;
        }
        Throwable failure = null;
        try {
            state = SessionState.CLOSED;
            var cleanup = new CleanupAccumulator();
            cleanup.attempt(this::collectClosingEvidence);
            cleanup.attempt(media::close);
            if (denoiser != null) cleanup.attempt(() -> media.callbacksStopped()
                    .whenComplete((ignored, error) -> observeSafely("denoise", () -> denoiser.close(timing))));
            cleanup.rethrowIfFailed();
        } catch (RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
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
                downlink.reset();
                attached = connection.getAndSet(null);
            }
            CleanupAccumulator cleanup = new CleanupAccumulator();
            if (mediaEvidence != null) cleanup.attempt(() -> observeSafely("publish", mediaEvidence::publish));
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
