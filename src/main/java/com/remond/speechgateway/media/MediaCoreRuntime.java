package com.remond.speechgateway.media;

import com.remond.speechgateway.media.webrtc.WebRtcChannels;
import com.remond.speechgateway.media.engine.PacketEngine;
import com.remond.speechgateway.media.dsp.NativeCodec;
import com.remond.speechgateway.media.dsp.NativeMedia;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.RecordingProperties;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.Counter;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import org.bouncycastle.crypto.tls.ProtocolVersion;
import org.restcomm.media.core.component.dsp.DspFactoryImpl;
import org.restcomm.media.core.network.deprecated.RtpPortManager;
import org.restcomm.media.core.network.deprecated.UdpManager;
import org.restcomm.media.core.rtp.ChannelsManager;
import org.restcomm.media.core.rtp.channels.AudioChannel;
import org.restcomm.media.core.rtp.channels.MediaChannelProvider;
import org.restcomm.media.core.rtp.crypto.AlgorithmCertificate;
import org.restcomm.media.core.rtp.crypto.CipherSuite;
import org.restcomm.media.core.rtp.crypto.DtlsSrtpServerProvider;
import org.restcomm.media.core.rtp.sdp.SdpFactory;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.ServiceScheduler;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.SdpException;
import org.restcomm.media.core.sdp.SessionDescription;
import org.restcomm.media.core.sdp.SessionDescriptionParser;
import org.restcomm.media.core.sdp.fields.MediaDescriptionField;
import org.restcomm.media.core.sdp.format.AVProfile;
import org.restcomm.media.core.sdp.format.RTPFormats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

@Component
public class MediaCoreRuntime implements MediaRuntimePort, SmartLifecycle {

    private static final Logger LOGGER = LoggerFactory.getLogger(MediaCoreRuntime.class);
    private static final long SHARD_STALL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int RECORDING_STOP_SECONDS = 5;

    private final GatewayProperties properties;
    private final MediaCoreMetrics metrics;
    private final LongConsumer callbackDropRecorder;
    private final Runnable playbackDropRecorder;
    private final Set<MediaCoreSession> sessions = ConcurrentHashMap.newKeySet();
    private final Set<CallRecording> recordings = ConcurrentHashMap.newKeySet();
    private final AtomicInteger componentIds = new AtomicInteger(10_000);

    private volatile boolean running;
    private volatile List<Shard> shards = List.of();
    private ServiceScheduler serviceScheduler;
    private NioEventLoopGroup rtpSendClocks;
    private volatile UdpManager udpManager;
    private volatile UdpPollProgress udpPollProgress;
    private int nextShard;
    private CompletableFuture<Void> recordingDrain;

    record Shard(PriorityQueueScheduler scheduler, java.util.function.IntFunction<MediaChannelProvider> provider, AtomicInteger occupied,
            AtomicInteger closing, AtomicLong lastOutput) {
        Shard(PriorityQueueScheduler scheduler, java.util.function.IntFunction<MediaChannelProvider> provider, AtomicLong lastOutput) {
            this(scheduler, provider, new AtomicInteger(), new AtomicInteger(), lastOutput);
        }

        boolean isReady(long now) {
            return scheduler.isHealthy() && now - lastOutput.get() < SHARD_STALL_NANOS;
        }
    }

    private final RecordingProperties recording;

    public MediaCoreRuntime(GatewayProperties properties, MeterRegistry registry) {
        this(properties, registry, new RecordingProperties(null, null));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MediaCoreRuntime(GatewayProperties properties, MeterRegistry registry, RecordingProperties recording) {
        this.recording = recording;
        this.properties = properties;
        this.metrics = new MediaCoreMetrics(registry, properties.media().schedulerShards(), this::shards,
                () -> udpManager);
        this.callbackDropRecorder = counterRecorder(registry);
        this.playbackDropRecorder = registry.counter("speech.gateway.outbound.queue.drops")::increment;
        registry.gauge("speech.gateway.media.udp.ready", this, runtime -> runtime.isUdpReady() ? 1 : 0);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }

        GatewayProperties.Media media = properties.media();
        if (!shards.isEmpty() || recordingDrain != null) {
            throw new IllegalStateException("上次 Media Core 停机尚未完成");
        }
        if (!media.isSchedulerShardCountValid()) {
            throw new IllegalArgumentException("MEDIA_SCHEDULER_SHARDS 必须在 CPU 预算内取 1、2 或 4");
        }
        serviceScheduler = new ServiceScheduler();

        RtpPortManager portManager = new RtpPortManager(media.minPort(), media.maxPort());
        udpManager = new UdpManager(serviceScheduler, portManager, portManager);
        udpManager.setBindAddress(media.bindAddress());
        udpManager.setLocalBindAddress(media.bindAddress());
        udpManager.setExternalAddress(media.advertiseAddress());
        udpManager.setRtpTimeout(media.rtpTimeoutSeconds());
        udpPollProgress = new UdpPollProgress(serviceScheduler);
        udpManager.setPollObserver(metrics.udpObserver(udpPollProgress::recordPoll));

        RTPFormats formats = new RTPFormats(6);
        formats.add(AVProfile.audio.find(0).clone());
        formats.add(AVProfile.audio.find(8).clone());
        if (NativeMedia.extended()) {
            for (int pt:new int[]{9,18,111}) formats.add(AVProfile.audio.find(pt).clone());
        }
        formats.add(AVProfile.audio.find(AVProfile.telephoneEventsID).clone());

        // 明文 RTP 仍被旧 RtpChannel 强制要求一个 provider；未启用 DTLS 时不会加载证书。
        DtlsSrtpServerProvider plainRtpProvider = new DtlsSrtpServerProvider(
                ProtocolVersion.DTLSv10,
                ProtocolVersion.DTLSv12,
                new CipherSuite[] {CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256},
                "",
                "",
                AlgorithmCertificate.RSA);

        DspFactoryImpl dspFactory = new DspFactoryImpl();
        dspFactory.addCodec(org.restcomm.media.core.codec.g711.ulaw.Encoder.class.getName());
        dspFactory.addCodec(org.restcomm.media.core.codec.g711.ulaw.Decoder.class.getName());
        dspFactory.addCodec(org.restcomm.media.core.codec.g711.alaw.Encoder.class.getName());
        dspFactory.addCodec(org.restcomm.media.core.codec.g711.alaw.Decoder.class.getName());
        int count = media.schedulerShards();
        int cpu = Runtime.getRuntime().availableProcessors();
        List<Shard> configured = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            AtomicLong lastOutput = new AtomicLong(System.nanoTime());
            PriorityQueueScheduler scheduler = new PriorityQueueScheduler(new WallClock(),
                    workerShare(cpu * 2, count, index), workerShare(Math.max(1, cpu / 2), count, index),
                    "media-shard-" + index, metrics.schedulerObserver(index, lastOutput));
            var providers=new java.util.concurrent.ConcurrentHashMap<Integer,MediaChannelProvider>();
            configured.add(new Shard(scheduler, size->providers.computeIfAbsent(size, ms->{
                ChannelsManager manager=new ChannelsManager(udpManager,formats,plainRtpProvider);
                manager.setScheduler(scheduler);
                manager.setJitterBufferSize(ms);
                return new MediaChannelProvider(manager,dspFactory);
            }),lastOutput));
        }
        shards = List.copyOf(configured);
        nextShard = 0;

        try {
            rtpSendClocks = new NioEventLoopGroup(count, new DefaultThreadFactory("rtp-send-clock", true));
            serviceScheduler.start();
            udpManager.start();
            udpPollProgress.awaitStartup();
            for (Shard shard : shards) {
                shard.scheduler().start();
            }
            running = true;
        } catch (RuntimeException | Error startupFailure) {
            try {
                stopMedia();
            } catch (RuntimeException | Error cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
            throw startupFailure;
        }
    }

    private static int workerShare(int budget, int count, int index) {
        return budget / count + (index < budget % count ? 1 : 0);
    }

    List<Shard> shards() {
        return shards;
    }

    public boolean isUdpReady() {
        UdpPollProgress progress = udpPollProgress;
        return running && progress != null && progress.isReady();
    }

    public int readyShardCount() {
        if (!running) {
            return 0;
        }
        long now = System.nanoTime();
        return (int) shards.stream().filter(shard -> shard.isReady(now)).count();
    }

    private Shard reserveShard() {
        long now = System.nanoTime();
        int preferred = -1;
        int minimum = Integer.MAX_VALUE;
        for (int offset = 0; offset < shards.size(); offset++) {
            int index = (nextShard + offset) % shards.size();
            Shard candidate = shards.get(index);
            int occupied = candidate.occupied().get();
            if (candidate.isReady(now) && occupied < minimum) {
                preferred = index;
                minimum = occupied;
            }
        }
        if (preferred < 0) {
            throw new IllegalStateException("无健康的 Media Core 调度分片");
        }
        nextShard = (preferred + 1) % shards.size();
        Shard selected = shards.get(preferred);
        selected.occupied().incrementAndGet();
        return selected;
    }

    @Override
    public MediaSessionPort open(MediaSessionSpec specification) {
        List<Shard> openingShards = shards;
        requireRunning();
        MediaDescriptionField remoteAudio = parseRemoteAudio(specification.remoteSdp());
        try (CallRecording.Prepared prepared = specification.browserRecording()
                ? CallRecording.prepare(recording, specification.sessionId(), true, specification.recordingLeg())
                : prepareRecording(specification.sessionId())) {
            long waiting = System.nanoTime();
            long entered = waiting;
            long holding = 0;
            try {
                synchronized (this) {
                    entered = System.nanoTime();
                    try {
                        requireRunning();
                        if (shards != openingShards) {
                            throw new IllegalStateException("Media Core runtime 在建连期间已重启");
                        }
                        if (!isUdpReady()) {
                            throw new MediaTransportUnavailableException();
                        }
                        return openLocked(specification, remoteAudio, prepared);
                    } catch (RejectedExecutionException error) {
                        if (!isUdpReady()) {
                            throw new MediaTransportUnavailableException(error);
                        }
                        throw error;
                    } finally {
                        holding = System.nanoTime() - entered;
                    }
                }
            } finally {
                metrics.openedUnderLock(entered - waiting, holding);
            }
        }
    }

    CallRecording.Prepared prepareRecording(String sessionId) {
        return CallRecording.prepare(recording, sessionId);
    }

    private MediaDescriptionField parseRemoteAudio(String sdp) {
        long start = System.nanoTime();
        try {
            SessionDescription remote = SessionDescriptionParser.parse(sdp);
            MediaDescriptionField remoteAudio = remote.getMediaDescription(AudioChannel.MEDIA_TYPE);
            if (remoteAudio == null || remoteAudio.getConnection() == null) {
                throw new IllegalArgumentException("SDP 缺少 audio 或 connection");
            }
            return remoteAudio;
        } catch (SdpException e) {
            throw new IllegalArgumentException("无法建立 Media Core RTP 会话", e);
        } finally {
            metrics.parsedSdp(start);
        }
    }

    private void requireRunning() {
        if (!running) {
            throw new IllegalStateException("Media Core runtime 尚未启动");
        }
    }

    private MediaSessionPort openLocked(MediaSessionSpec specification, MediaDescriptionField remoteAudio,
            CallRecording.Prepared prepared) {
        Shard shard = reserveShard();
        AudioChannel channel = null;
        CallRecording capture = null;
        PacketEngine engine = null;
        boolean success = false;
        try {
            var rtc = specification.webRtc();
            int ms=specification.jitterMs()==null?properties.media().jitterBufferMs():specification.jitterMs();
            channel = rtc == null ? shard.provider().apply(ms).provideAudioChannel()
                    : WebRtcChannels.create(rtc, udpManager, shard.scheduler(), ms);

            channel.open();
            // Media Core 在 CNAME 为空时会生成不完整的 a=ssrc 行；固定为安全、可复现的值。
            channel.setCname("speech-gateway.local");
            long binding = System.nanoTime();
            try {
                channel.bind(false, remoteAudio.isRtcpMux());
            } finally {
                metrics.boundTransport(binding);
            }
            channel.negotiateFormats(remoteAudio);
            if (!channel.containsNegotiatedFormats()) {
                throw new IllegalArgumentException("SDP 没有可协商的音频");
            }
            String answer;
            if (rtc != null) {
                channel.enableICE(properties.media().advertiseAddress(), true);
                channel.enableDTLS("sha-256", rtc.fingerprint());
                answer = rtc.answer(channel);
            } else {
                String remoteAddress = remoteAudio.getConnection().getAddress();
                channel.connectRtp(remoteAddress, remoteAudio.getPort());
                if (!remoteAudio.isRtcpMux()) {
                    channel.connectRtcp(remoteAddress, remoteAudio.getRtcpPort());
                }

                answer = SdpFactory.buildSdp(
                        false,
                        channel.getRtpAddress(),
                        properties.media().advertiseAddress(),
                        channel).toString().replace("\n", "\r\n");
            }
            var negotiated=channel.getNegotiatedFormats().toArray();
            var speech=java.util.Arrays.stream(negotiated)
                    .filter(f -> !AVProfile.isDtmf(f)).findFirst().orElseThrow();
            Codec selected=Codec.parse(speech.getFormat().getName().toString());
            if (selected.extension()) {
                if (!NativeMedia.extended() || !specification.policy().extended()) throw new IllegalArgumentException("扩展编码未就绪");
                var parameters=remoteAudio.getFormat(speech.getID());
                String opts=parameters==null || parameters.getParameters()==null ? null : parameters.getParameters().getParams();
                CodecProfile profile=rtc==null?CodecProfile.of(selected,speech.getID(),opts):rtc.format();
                engine=new PacketEngine(new NativeCodec(profile),ms,System::nanoTime,specification.policy().adaptive());
                channel.setAudioEngine(engine);
                if (rtc==null && !profile.parameters(true).isEmpty()) {
                    String prefix="a=fmtp:"+profile.pt()+" ";
                    answer=answer.lines().filter(l -> !l.startsWith(prefix)).collect(java.util.stream.Collectors.joining("\r\n"))
                            +"\r\n"+profile.parameters(true)+"\r\n";
                }
            } else if (specification.policy().adaptive() || remoteAudio.getPtime()!=null && remoteAudio.getPtime().getTime()!=20) {
                var formats = channel.getNegotiatedFormats();
                int pt = formats.find(0)!=null ? 0 : formats.find(8)!=null ? 8 : -1;
                if (pt>=0) {
                    engine = PacketEngine.narrow(pt,ms,specification.policy().adaptive());
                    channel.setAudioEngine(engine);
                }
            }
            int componentId = componentIds.getAndAdd(10);
            MediaCoreSession[] holder = new MediaCoreSession[1];
            if (prepared != null) {
                capture = prepared.start(this::trackRecording,selected.pcmRate());
            }
            MediaCoreSession session = new MediaCoreSession(
                    channel,
                    shard.scheduler(),
                    rtpSendClocks.next(),
                    componentId,
                    specification.outboundQueueFrames(),
                    answer,
                    shard.closing()::incrementAndGet,
                    () -> {
                        sessions.remove(holder[0]);
                        shard.closing().decrementAndGet();
                        shard.occupied().decrementAndGet();
                    },
                    metrics::callbackStarted,
                    callbackDropRecorder,
                    playbackDropRecorder,
                    capture,engine,specification.policy().frontend(),speech.getID());
            if (rtc==null && !remoteAudio.isRtcpMux()) {
                session.initialPeer(new com.remond.speechgateway.media.rtp.RtpEndpoint(
                        remoteAudio.getConnection().getAddress(),remoteAudio.getPort(),
                        remoteAudio.getPtime()==null?20:remoteAudio.getPtime().getTime(),
                        com.remond.speechgateway.media.rtp.RtpEndpoint.Direction.DUPLEX),ms);
            }
            if (rtc == null && "127.0.0.1".equals(remoteAudio.getConnection().getAddress()))
                session.enableLocalDownlink(specification.sessionId(), remoteAudio.getPort());
            holder[0] = session;
            sessions.add(session);
            success = true;
            if (!isUdpReady()) {
                session.close();
                throw new MediaTransportUnavailableException();
            }
            if (!shard.isReady(System.nanoTime())) {
                session.close();
                throw new IllegalStateException("Media Core 调度分片在建连期间失效");
            }
            return session;
        } catch (IOException e) {
            throw new IllegalArgumentException("无法建立 Media Core RTP 会话", e);
        } finally {
            if (!success) {
                if (engine != null) engine.close();
                if (capture != null) {
                    capture.close();
                }
                try {
                    if (channel != null && channel.isOpen()) {
                        channel.close();
                    }
                } finally {
                    shard.occupied().decrementAndGet();
                }
            }
        }
    }

    private void trackRecording(CallRecording capture) {
        recordings.add(capture);
        capture.finished().thenRun(() -> recordings.remove(capture));
    }

    @Override
    public void stop() {
        CompletableFuture<Void> drain;
        List<CallRecording> pending = null;
        synchronized (this) {
            if (recordingDrain == null) {
                stopMedia();
                pending = List.copyOf(recordings);
                if (pending.isEmpty()) {
                    return;
                }
                recordingDrain = new CompletableFuture<>();
            }
            drain = recordingDrain;
        }
        if (pending == null) {
            drain.join();
            return;
        }
        try {
            awaitRecordings(pending);
        } finally {
            synchronized (this) {
                recordingDrain = null;
                drain.complete(null);
            }
        }
    }

    private void awaitRecordings(List<CallRecording> pending) {
        CompletableFuture<?>[] completion = pending.stream().map(CallRecording::finished)
                .toArray(CompletableFuture<?>[]::new);
        try {
            CompletableFuture.allOf(completion).get(RECORDING_STOP_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            LOGGER.warn("Recordings still finalizing at shutdown: {}", pending.stream()
                    .filter(capture -> !capture.finished().isDone()).map(CallRecording::sessionId).toList());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Interrupted while waiting for recordings to finalize");
        } catch (ExecutionException failed) {
            LOGGER.warn("Unable to finalize recordings before shutdown", failed.getCause());
        }
    }

    // Called under the lifecycle lock. Recording writers do not need that lock to finish.
    private void stopMedia() {
        if (shards.isEmpty()) {
            return;
        }
        running = false;
        CleanupAccumulator schedulers = new CleanupAccumulator();
        for (Shard shard : shards) {
            schedulers.attempt(shard.scheduler()::stop);
        }
        // Retain channels and block restart if a worker still owns media state.
        schedulers.rethrowIfFailed();

        CleanupAccumulator cleanup = new CleanupAccumulator();
        for (MediaCoreSession session : Set.copyOf(sessions)) {
            cleanup.attempt(session::close);
        }
        sessions.clear();
        if (rtpSendClocks != null) {
            cleanup.attempt(() -> rtpSendClocks.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly());
        }
        cleanup.attempt(udpManager::stop);
        cleanup.attempt(this::stopServiceScheduler);
        cleanup.rethrowIfFailed();
        shards = List.of();
        udpManager = null;
        udpPollProgress = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MIN_VALUE + 100;
    }

    private void stopServiceScheduler() {
        serviceScheduler.stop();
        try {
            if (!serviceScheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Media Core UDP 调度线程未退出");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Media Core UDP 调度退出时被中断", interrupted);
        }
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    private static LongConsumer counterRecorder(MeterRegistry registry) {
        Counter counter = Objects.requireNonNull(registry, "registry")
                .counter("speech.gateway.media.callback.drops");
        return count -> counter.increment(count);
    }

}
