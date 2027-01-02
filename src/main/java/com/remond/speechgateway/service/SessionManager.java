package com.remond.speechgateway.service;

import com.remond.speechgateway.diagnostics.signal.CallTrace;
import com.remond.speechgateway.config.MediaPolicySource;

import com.remond.speechgateway.routing.DirectPolicy;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.SessionSetupProperties;
import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.SessionSnapshot;
import com.remond.speechgateway.media.MediaRuntimePort;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.MediaSessionSpec;
import com.remond.speechgateway.media.MediaTransportUnavailableException;
import com.remond.voice.trace.VoiceTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

@Service
public final class SessionManager implements SmartLifecycle {

    private static final Logger LOGGER = LoggerFactory.getLogger(SessionManager.class);
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;
    private static final int CLEANUP_PHASE_SECONDS = 2;

    private enum Stage { QUEUED, RUNNING, PUBLISHED, CLOSING, CANCELLED }

    private final MediaRuntimePort mediaRuntime;
    private final SpeechPipeline pipeline;
    private final GatewayProperties properties;
    private final SessionSetupProperties setupProperties;
    private final Object registrationLock = new Object();
    private final ConcurrentMap<String, Setup> sessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Setup> callIndex = new ConcurrentHashMap<>();
    private final int capacity;
    private final int maximumSessions;
    private final AtomicInteger mediaSlots = new AtomicInteger();
    private final AtomicInteger pendingBusinessCleanup = new AtomicInteger();
    private final ThreadPoolExecutor setupPool;
    private final ThreadPoolExecutor mediaCleanupPool;
    private final ThreadPoolExecutor businessCleanupPool;
    private final ScheduledThreadPoolExecutor deadlines;
    private final MeterRegistry registry;
    private final VoiceTrace timing = VoiceTrace.fromEnvironment("media-gateway");
    private final Counter created;
    private final Counter closed;
    private final Counter staleGenerationDrops;
    private final Counter outboundQueueDrops;

    @Autowired(required = false)
    private DirectPolicy direct;
    @Autowired(required = false)
    private BrowserPeer activeCall;
    @Autowired(required=false) private CallTrace tracing = CallTrace.OFF;
    public CallTrace tracing() { return tracing; }
    public MediaPolicySource.Selection mediaPolicy(String number,String channel) {
        return buffers==null ? null:buffers.select(number,channel);
    }
    @Autowired(required=false) private MediaPolicySource buffers;
    private volatile boolean running = true;
    private volatile boolean mediaCleanupDrained;

    public SessionManager(MediaRuntimePort mediaRuntime, SpeechPipeline pipeline,
            GatewayProperties properties, MeterRegistry registry) {
        this(mediaRuntime, pipeline, properties, registry, new SessionSetupProperties(4, 128, 2000, 15000));
    }

    @Autowired
    public SessionManager(MediaRuntimePort mediaRuntime, SpeechPipeline pipeline,
            GatewayProperties properties, MeterRegistry registry, SessionSetupProperties setupProperties) {
        this.mediaRuntime = mediaRuntime;
        this.pipeline = pipeline;
        this.properties = properties;
        this.registry = registry;
        this.setupProperties = setupProperties;
        var media = properties.media();
        capacity = media.maxPort() / 2 - (media.minPort() + 1) / 2 + 1;
        // Media slots are independent of the capped number of closing business sessions.
        maximumSessions = capacity + Math.max(capacity, 32);
        businessCleanupPool = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> daemon(task, "gateway-business-cleanup"));
        businessCleanupPool.allowCoreThreadTimeOut(true);
        mediaCleanupPool = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> daemon(task, "gateway-media-cleanup")) {
            @Override
            protected void terminated() {
                mediaCleanupDrained = true;
                stopBusinessCleanupIfDrained();
            }
        };
        mediaCleanupPool.allowCoreThreadTimeOut(true);
        setupPool = new ThreadPoolExecutor(setupProperties.workers(), setupProperties.workers(),
                30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(setupProperties.queueCapacity()),
                task -> daemon(task, "gateway-session-setup")) {
            @Override
            protected void terminated() {
                mediaCleanupPool.shutdown();
            }
        };
        setupPool.allowCoreThreadTimeOut(true);
        deadlines = new ScheduledThreadPoolExecutor(1, task -> daemon(task, "gateway-session-setup-deadline"));
        deadlines.setRemoveOnCancelPolicy(true);
        deadlines.setKeepAliveTime(30, TimeUnit.SECONDS);
        deadlines.allowCoreThreadTimeOut(true);
        created = registry.counter("speech.gateway.sessions.opened");
        closed = registry.counter("speech.gateway.sessions.closed");
        staleGenerationDrops = registry.counter("speech.gateway.stale.generation.drops");
        outboundQueueDrops = registry.counter("speech.gateway.outbound.queue.drops");
        registry.gauge("speech.gateway.active.sessions", this,
                manager -> manager.sessions.values().stream().filter(entry -> entry.session != null).count());
        registry.gauge("speech.gateway.media.slots.used", mediaSlots, AtomicInteger::get);
        registry.gauge("speech.gateway.probe.quarantined", this, owner -> owner.probeFailure == null ? 0 : 1);
        registry.gauge("speech.gateway.cleanup.business.pending", pendingBusinessCleanup, AtomicInteger::get);
        registry.gauge("speech.gateway.setup.queue.depth", setupPool, pool -> pool.getQueue().size());
        registry.gauge("speech.gateway.cleanup.queue.depth", mediaCleanupPool, pool -> pool.getQueue().size());
        registry.gauge("speech.gateway.cleanup.active", mediaCleanupPool, ThreadPoolExecutor::getActiveCount);
        registry.gauge("speech.gateway.cleanup.business.queue.depth", businessCleanupPool,
                pool -> pool.getQueue().size());
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private AudioProbe probe;
    private volatile Throwable probeFailure;

    /** 单路短时返听。只占媒体端口，至少为正常来电留一席，不装配模型或业务流水线。 */
    public synchronized AudioProbe openAudioProbe(com.remond.speechgateway.media.webrtc.WebRtcOffer offer) {
        synchronized(registrationLock) {
            if (probeFailure != null) throw new IllegalStateException("返听清理失败，已隔离端口");
            if(!running || probe!=null || availableMediaSlots()<2) throw new IllegalStateException("没有闲置的探测席位");
            mediaSlots.incrementAndGet();
        }
        MediaSessionPort media;
        try {
            media = mediaRuntime.open(new MediaSessionSpec("rtc-" + UUID.randomUUID(), offer.codecView(), 8, offer));
        } catch (RuntimeException | Error failure) {
            mediaSlots.decrementAndGet();
            throw failure;
        }
        AudioProbe opened = new AudioProbe(media);
        probe = opened;
        try {
            opened.listen();
            return opened;
        } catch (RuntimeException | Error failure) {
            try { opened.close(); }
            catch (RuntimeException | Error closing) {
                if (failure != closing) failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    public final class AudioProbe implements AutoCloseable {
        private final MediaSessionPort media;
        private final java.util.concurrent.atomic.LongAdder returned=new java.util.concurrent.atomic.LongAdder();

        private AudioProbe(MediaSessionPort media) { this.media = media; }

        private void listen() {
            media.setPcmListener(frame -> {
                if (frame.original()) media.offerWide(1, frame.pcm16le(), frame.wide16(), returned::increment, false);
            });
        }
        public String answer(){return media.sdpAnswer();}
        public java.util.Map<String,Object> metrics() {
            return java.util.Map.of("packets",media.receivedRtpPackets(),"returned",returned.sum(),
                    "audio",media.audioMetrics());
        }
        @Override public void close() {
            synchronized(SessionManager.this) {
                if (probe != this) return;
                probe = null;
                try {
                    media.close();
                    mediaSlots.decrementAndGet();
                } catch (RuntimeException | Error failure) {
                    // 未确认媒体关闭时禁止复用端口，其他会话仍可正常回收。
                    probeFailure = failure;
                    registry.counter("speech.gateway.probe.cleanup.failed").increment();
                    LOGGER.warn("返听媒体清理失败，端口已隔离 cause={}", failure.getClass().getSimpleName());
                    throw failure;
                }
            }
        }
    }

    public int availableMediaSlots() {
        return capacity - mediaSlots.get();
    }

    public boolean hasAdmissionCapacity() {
        return availableMediaSlots() > 0 && sessions.size() < maximumSessions
                && setupPool.getQueue().remainingCapacity() > 0;
    }

    public GatewaySession create(SessionCreateCommand command) {
        return await(submit(command, true, command.calledNumber()));
    }

    public Setup beginSipSession(SessionCreateCommand command) {
        return beginSipSession(command, command.calledNumber());
    }

    public Setup beginSipSession(SessionCreateCommand command, String traceDestination) {
        return submit(command, false, traceDestination);
    }

    public Setup beginSipSession(SessionCreateCommand command, String traceDestination, CallJournal journal) {
        return submit(command, false, traceDestination, journal);
    }

    public long sipTimeoutMs() {
        return setupProperties.sipTimeoutMs();
    }

    public void observeSip(String phase, long started) {
        record(phase, started);
    }

    public void sipUnavailable(String reason) {
        registry.counter("speech.gateway.sip.unavailable", "reason", reason).increment();
    }

    private Setup submit(SessionCreateCommand command, boolean reuseCallId, String traceDestination) {
        return submit(command, reuseCallId, traceDestination, CallJournal.disabled());
    }

    private Setup submit(SessionCreateCommand command, boolean reuseCallId, String traceDestination, CallJournal journal) {
        if (command.modelSampleRate() != 8000 && command.modelSampleRate() != 16000) {
            throw new IllegalArgumentException("model_sample_rate 只支持 8000 或 16000");
        }
        String id = command.sessionId() == null || command.sessionId().isBlank()
                ? UUID.randomUUID().toString()
                : validatedSessionId(command.sessionId());
        String callId = command.callId() == null ? "" : command.callId().trim();
        synchronized (registrationLock) {
            if (!running) {
                throw unavailable("shutting_down");
            }
            Setup existing = callIndex.get(callId);
            if (existing != null) {
                if (reuseCallId && existing.stage != Stage.CANCELLED && existing.stage != Stage.CLOSING) {
                    if (!existing.matchesRetry(command)) throw new SessionConflictException();
                    return existing;
                }
                if (existing.stage == Stage.CANCELLED || existing.stage == Stage.CLOSING) {
                    throw unavailable("session_closing");
                }
                throw new IllegalStateException("call id 已有媒体会话: " + callId);
            }
            if (sessions.containsKey(id)) {
                throw new IllegalStateException("session id 已存在: " + id);
            }
            // 在同一把登记锁下保留模型席位，直到旧后端清理完毕。
            if (direct != null && direct.usesAtd(command.calledNumber())
                    && sessions.values().stream().filter(x -> direct.usesAtd(x.command.calledNumber()))
                            .limit(direct.atdCapacity()).count() >= direct.atdCapacity()) {
                throw unavailable("atd_capacity");
            }
            if (command.webSocket() == null && mediaSlots.get() >= capacity) {
                throw unavailable("media_capacity");
            }
            if (sessions.size() >= maximumSessions) {
                throw unavailable("cleanup_capacity");
            }
            Setup entry = new Setup(id, callId, command, traceDestination, journal, reuseCallId);
            entry.timing.mark("sip.setup.enqueued", 0);
            if (entry.holdsMediaSlot) mediaSlots.incrementAndGet();
            sessions.put(id, entry);
            if (!callId.isEmpty()) {
                callIndex.put(callId, entry);
            }
            entry.timeout = deadlines.schedule(() -> cancel(entry, "local_timeout", true),
                    setupProperties.localTimeoutMs(), TimeUnit.MILLISECONDS);
            try {
                setupPool.execute(entry.job);
            } catch (RejectedExecutionException rejected) {
                forget(entry);
                throw unavailable("setup_queue_full");
            }
            return entry;
        }
    }

    private SessionSetupException unavailable(String reason) {
        registry.counter("speech.gateway.setup.rejected", "reason", reason).increment();
        return new SessionSetupException(reason);
    }

    private static GatewaySession await(Setup entry) {
        try {
            return entry.result.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SessionSetupException("setup_interrupted");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException error) {
                throw error;
            }
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(failure.getCause());
        }
    }

    private GatewaySession build(Setup entry) {
        var command = entry.command;
        String channel = command.webSocket()!=null ? "ws" : command.webRtc()!=null ? "webrtc" : "udp";
        var leg = entry.callId.isBlank()?CallTrace.Leg.OFF:tracing.attach(entry.callId,
                entry.journal.enabled()?entry.journal.id():"",channel,entry.id);
        entry.released.whenComplete((ignored,failure)->leg.release(failure==null));
        var policy=command.mediaPolicy()!=null?command.mediaPolicy():mediaPolicy(command.calledNumber(),channel);
        if (policy!=null) {
            if (command.webSocket()!=null) command.webSocket().configure(policy.frames(),policy.effective().frontend());
            leg.event("buffer","selected","",Map.of("policy",policy));
        }
        int queueFrames = Math.max(1, properties.agent().maxBufferedMilliseconds() / 20);
        long opening = System.nanoTime();
        MediaSessionPort media;
        boolean mediaOpened = false;
        try {
            // 浏览器在原 WS 内交换 RTP。不给它另配 UDP 端口，也不把私有 SDP 交给 Media Core。
            media = command.webSocket() != null ? command.webSocket()
                    : mediaRuntime.open(new MediaSessionSpec(entry.id, command.remoteSdp(), queueFrames,
                    command.webRtc(), command.webRtc() != null && command.recordPeer(),
                    command.pairing() == null ? MediaSessionSpec.RecordingLeg.SINGLE :
                            command.pairing().startsWith("s-") ? MediaSessionSpec.RecordingLeg.STANDBY :
                                    MediaSessionSpec.RecordingLeg.PRIMARY,policy==null?null:policy.requested(),
                    policy==null?null:policy.effective()));
            mediaOpened = true;
        } catch (MediaTransportUnavailableException error) {
            throw unavailable("media_udp_unavailable");
        } finally {
            record("media_open", opening);
            entry.timing.elapsed("media.open", 0, opening, mediaOpened);
            if (entry.journal.enabled()) entry.journal.event("media_open",0,-1,"",Map.of(
                    "ok",mediaOpened,"durationMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-opening)));
        }
        try {
            synchronized (registrationLock) {
                if (!running || entry.stage != Stage.RUNNING) {
                    throw new SessionSetupException("setup_cancelled");
                }
            }
            return new GatewaySession(entry.id, entry.callId, command.remoteRtpAddress(), command.codec(),
                    command.modelSampleRate(), properties.agent().maxBufferedMilliseconds() * 16,
                    media, pipeline, command.translationLanguages(), command.calledNumber(),
                    staleGenerationDrops, outboundQueueDrops, entry.timing, command.uplinkDenoise(),
                    activeCall == null ? null : activeCall.endpoint(entry.id, command), entry.journal)
                    .observe(leg,!leg.protectedCall() && command.pairing()==null && command.calledNumber()!=null && !entry.id.startsWith("probe-"));
        } catch (RuntimeException | Error error) {
            synchronized (registrationLock) {
                entry.stage = Stage.CLOSING;
                enqueueCleanup(entry, media::close, null, false);
            }
            throw error;
        }
    }

    private void runSetup(Setup entry) {
        synchronized (registrationLock) {
            if (entry.stage == Stage.CANCELLED) {
                // Cancellation can win after the executor takes the job.
                forget(entry);
                return;
            }
            entry.stage = Stage.RUNNING;
        }
        record("queue", entry.submitted);
        entry.timing.elapsed("sip.setup.queue", 0, entry.submitted, true);
        GatewaySession prepared;
        long start = System.nanoTime();
        try {
            prepared = build(entry);
        } catch (RuntimeException | Error failure) {
            synchronized (registrationLock) {
                if (entry.stage != Stage.CLOSING) {
                    forget(entry);
                }
            }
            entry.timing.elapsed("sip.setup.local", 0, start, false);
            entry.result.completeExceptionally(failure);
            if (failure instanceof Error fatal) {
                throw fatal;
            }
            return;
        } finally {
            record("local_setup", start);
        }

        entry.timing.elapsed("sip.setup.local", 0, start, true);
        boolean published;
        boolean localTimeout;
        synchronized (registrationLock) {
            localTimeout = System.nanoTime() - entry.deadline >= 0;
            published = running && entry.stage == Stage.RUNNING && !localTimeout;
            entry.timeout.cancel(false);
            if (published) {
                entry.session = prepared;
                entry.stage = Stage.PUBLISHED;
            } else {
                entry.stage = Stage.CLOSING;
                enqueueCleanup(entry, prepared::closeMedia, prepared, false);
            }
        }
        if (published) {
            created.increment();
            entry.result.complete(prepared);
        } else {
            entry.result.completeExceptionally(new SessionSetupException(localTimeout ? "local_timeout" : "setup_cancelled"));
        }
    }

    private void cancel(Setup entry, String reason, boolean onlyPending) {
        synchronized (registrationLock) {
            if (sessions.get(entry.id) != entry || entry.stage == Stage.CANCELLED || entry.stage == Stage.CLOSING
                    || (onlyPending && entry.stage == Stage.PUBLISHED)) {
                return;
            }
            entry.timeout.cancel(false);
            GatewaySession published = entry.session;
            if (published != null) {
                entry.session = null;
                entry.stage = Stage.CLOSING;
                enqueueCleanup(entry, published::closeMedia, published, true);
            } else {
                entry.stage = Stage.CANCELLED;
                if (setupPool.remove(entry.job)) {
                    forget(entry);
                }
            }
        }
        entry.result.completeExceptionally(new SessionSetupException(reason));
    }

    // Called under registrationLock, with at most one close job per reservation.
    private void enqueueCleanup(Setup entry, Runnable closeMedia, GatewaySession session, boolean published) {
        if (session != null) {
            pendingBusinessCleanup.incrementAndGet();
        }
        var mediaPhase = new CompletableFuture<Void>();
        long start = observeCleanup("media", mediaPhase);
        mediaCleanupPool.execute(() -> {
            boolean reserved = entry.holdsMediaSlot;
            Throwable mediaFailure = runClose(closeMedia);
            if (mediaFailure == null) {
                synchronized (registrationLock) {
                    releaseMediaSlot(entry);
                }
                if (published) {
                    closed.increment();
                }
            }
            if (session != null && reserved) session.mediaCleanupFinished(mediaFailure == null);
            mediaPhase.complete(null);
            record("cleanup", start);
            entry.timing.elapsed("cleanup.media", 0, start, mediaFailure == null);

            if (session == null) {
                finishCleanup(entry, mediaFailure == null, mediaFailure);
                return;
            }
            // Callback termination never waits on a shared cleanup worker.
            CompletableFuture<Void> callbacks = callbackCompletion(session);
            long callbacksStart = observeCleanup("callbacks", callbacks);
            callbacks.whenComplete((ignored, callbackFailure) -> {
                record("cleanup_callbacks", callbacksStart);
                entry.timing.elapsed("cleanup.callbacks", 0, callbacksStart, callbackFailure == null);
                var businessPhase = new CompletableFuture<Void>();
                long businessStart = observeCleanup("business", businessPhase);
                businessCleanupPool.execute(() -> {
                    try {
                        Throwable businessFailure = runClose(session::closeBusiness);
                        entry.timing.elapsed("cleanup.business", 0, businessStart, businessFailure == null);
                        Throwable failure = appendFailure(mediaFailure, callbackFailure);
                        boolean canReleaseIdentity = mediaFailure == null && callbackFailure == null;
                        finishCleanup(entry, canReleaseIdentity, appendFailure(failure, businessFailure));
                    } finally {
                        businessPhase.complete(null);
                        record("cleanup_business", businessStart);
                        pendingBusinessCleanup.decrementAndGet();
                        stopBusinessCleanupIfDrained();
                    }
                });
            });
        });
    }

    private static CompletableFuture<Void> callbackCompletion(GatewaySession session) {
        try {
            return session.callbacksStopped().toCompletableFuture();
        } catch (RuntimeException | Error unavailable) {
            // 注册回调本身也可能失败，后续业务清理和配额结算仍需执行。
            return CompletableFuture.failedFuture(unavailable);
        }
    }

    private long observeCleanup(String phase, CompletableFuture<Void> completion) {
        long start = System.nanoTime();
        completion.copy().orTimeout(CLEANUP_PHASE_SECONDS, TimeUnit.SECONDS)
                .whenComplete((ignored, failure) -> {
                    if (failure instanceof TimeoutException) {
                        registry.counter("speech.gateway.cleanup.overdue", "phase", phase).increment();
                    }
                });
        return start;
    }

    private static Throwable runClose(Runnable close) {
        try {
            close.run();
            return null;
        } catch (RuntimeException | Error failure) {
            return failure;
        }
    }

    private static Throwable appendFailure(Throwable earlier, Throwable next) {
        if (earlier == null) {
            return next;
        }
        if (next != null && next != earlier) {
            earlier.addSuppressed(next);
        }
        return earlier;
    }

    private void finishCleanup(Setup entry, boolean canReleaseIdentity, Throwable failure) {
        if (canReleaseIdentity) {
            // Finished business failures must not consume the admission budget after media and callbacks are gone.
            synchronized (registrationLock) {
                forget(entry);
            }
        } else {
            entry.released.completeExceptionally(failure);
        }
        entry.timing.measure("call.lifecycle", 0, entry.submitted, System.nanoTime(), failure == null);
        entry.timing.mark("call.closed", 0);
        if (failure == null) {
            entry.cleanupResult.complete(null);
        } else {
            registry.counter("speech.gateway.cleanup.failed").increment();
            LOGGER.warn("Unable to fully close call {} session {}", entry.callId, entry.id, failure);
            entry.cleanupResult.completeExceptionally(failure);
        }
    }

    private void releaseMediaSlot(Setup entry) {
        if (entry.holdsMediaSlot) {
            entry.holdsMediaSlot = false;
            mediaSlots.decrementAndGet();
        }
    }

    private void stopBusinessCleanupIfDrained() {
        if (mediaCleanupDrained && pendingBusinessCleanup.get() == 0) {
            businessCleanupPool.shutdown();
        }
    }

    private void forget(Setup entry) {
        entry.timeout.cancel(false);
        if (sessions.remove(entry.id, entry)) {
            releaseMediaSlot(entry);
            if (!entry.callId.isEmpty()) {
                callIndex.remove(entry.callId, entry);
            }
            entry.released.complete(null);
        }
    }

    private void record(String phase, long started) {
        registry.timer("speech.gateway.setup.duration", "phase", phase)
                .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }

    private static String validatedSessionId(String id) {
        if (!SESSION_ID.matcher(id).matches()) {
            throw new IllegalArgumentException(
                    "session id 必须为 1..128 位 URL 安全字符：字母、数字、点、下划线或连字号");
        }
        return id;
    }

    public Optional<GatewaySession> find(String id) {
        Setup entry = sessions.get(id);
        return entry == null ? Optional.empty() : Optional.ofNullable(entry.session);
    }

    public Optional<GatewaySession> findByCallId(String callId) {
        if (callId == null || callId.isBlank()) {
            return Optional.empty();
        }
        Setup entry = callIndex.get(callId);
        return entry == null ? Optional.empty() : Optional.ofNullable(entry.session);
    }

    public GatewaySession require(String id) {
        return find(id).orElseThrow(() -> new SessionNotFoundException(id));
    }

    public List<SessionSnapshot> list(String callId) {
        return sessions.values().stream()
                .filter(entry -> callId == null || callId.isBlank() || entry.callId.equals(callId))
                .map(entry -> entry.session)
                .filter(Objects::nonNull)
                .map(GatewaySession::snapshot)
                .sorted(Comparator.comparing(SessionSnapshot::createdAt))
                .toList();
    }

    public boolean close(String id) {
        Setup entry = sessions.get(id);
        if (entry == null) {
            return false;
        }
        GatewaySession session;
        synchronized (registrationLock) {
            session = entry.session;
            if (session == null) {
                return false;
            }
            entry.session = null;
            entry.stage = Stage.CLOSING;
            enqueueCleanup(entry, session::closeMedia, session, true);
        }
        try {
            entry.cleanupResult.copy().orTimeout(3 * CLEANUP_PHASE_SECONDS, TimeUnit.SECONDS).join();
        } catch (CompletionException error) {
            if (error.getCause() instanceof TimeoutException) {
                throw new SessionSetupException("cleanup_timeout");
            }
            throw error;
        }
        return true;
    }

    public void closeAll() {
        stop();
    }

    @Override
    public void start() {
        if (!running) {
            throw new IllegalStateException("Session manager cannot restart after shutdown");
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 200;
    }

    @Override
    public synchronized void stop() {
        List<Setup> pending;
        synchronized (registrationLock) {
            if (!running) {
                return;
            }
            running = false;
            pending = List.copyOf(sessions.values());
        }
        var cleanup = new CleanupAccumulator();
        for (var entry : pending) cleanup.attempt(() -> cancel(entry, "shutting_down", false));
        cleanup.attempt(deadlines::shutdown);
        cleanup.attempt(setupPool::shutdown);
        if (probe != null) cleanup.attempt(probe::close);
        else if (probeFailure != null) cleanup.attempt(() -> {
            if (probeFailure instanceof Error fatal) throw fatal;
            throw (RuntimeException) probeFailure;
        });
        long shutdownDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SHUTDOWN_TIMEOUT_SECONDS);
        try {
            boolean drained = setupPool.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!drained || !awaitPool(mediaCleanupPool, shutdownDeadline)
                    || !awaitPool(businessCleanupPool, shutdownDeadline) || !sessions.isEmpty()) {
                LOGGER.warn("Media setup or cleanup still holds {} reservations after shutdown", sessions.size());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            cleanup.attempt(timing::close);
        }
        cleanup.rethrowIfFailed();
    }

    private static boolean awaitPool(ThreadPoolExecutor pool, long deadline) throws InterruptedException {
        return pool.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    public final class Setup {
        private final String id;
        private final String callId;
        private final SessionCreateCommand command;
        private final boolean reusable;
        private final CallJournal journal;
        private final VoiceTrace.Call timing;
        private final long submitted = System.nanoTime();
        private final long deadline = submitted + TimeUnit.MILLISECONDS.toNanos(setupProperties.localTimeoutMs());
        private final CompletableFuture<GatewaySession> result = new CompletableFuture<>();
        private final CompletableFuture<Void> released = new CompletableFuture<>();
        private final CompletableFuture<Void> cleanupResult = new CompletableFuture<>();
        private final Runnable job = () -> runSetup(this);
        private ScheduledFuture<?> timeout;
        private Stage stage = Stage.QUEUED;
        private boolean holdsMediaSlot;
        private volatile GatewaySession session;

        private Setup(String id, String callId, SessionCreateCommand command, String destination,
                CallJournal journal, boolean reusable) {
            this.reusable = reusable;
            this.id = id;
            this.callId = callId;
            this.command = command;
            this.holdsMediaSlot = command.webSocket() == null;
            this.journal = journal;
            String route = destination != null && destination.matches("99[0-9]{2}") ? destination : "default";
            timing = SessionManager.this.timing.call(id, route);
        }

        // REST 的 SDP 由规范化后的远端、编码和 telephone-event 生成。SIP 重传由信令层处理。
        private boolean matchesRetry(SessionCreateCommand retry) {
            return reusable && (retry.sessionId() == null || retry.sessionId().isBlank() || retry.sessionId().equals(id))
                    && command.codec() == retry.codec() && command.modelSampleRate() == retry.modelSampleRate()
                    && Objects.equals(command.remoteRtpAddress(), retry.remoteRtpAddress())
                    && Objects.equals(command.remoteSdp(), retry.remoteSdp())
                    && Objects.equals(command.calledNumber(), retry.calledNumber())
                    && Objects.equals(command.translationLanguages(), retry.translationLanguages())
                    && command.uplinkDenoise() == retry.uplinkDenoise();
        }

        public VoiceTrace.Call timing() {
            return timing;
        }

        public CompletionStage<GatewaySession> completion() {
            return result.minimalCompletionStage();
        }

        /** Completes successfully when the session ID and Call-ID leave the indexes. */
        public CompletionStage<Void> released() {
            return released.minimalCompletionStage();
        }

        public void cancel() {
            SessionManager.this.cancel(this, "setup_cancelled", false);
        }
    }
}
