package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.playbook.runtime.PlaybookService;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.atd.AtdOptions;
import com.remond.speechgateway.provider.atd.AtdSpeechCall;
import com.remond.speechgateway.provider.moss.MossSettings;
import com.remond.speechgateway.provider.moss.MossSpeech;
import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import com.remond.speechgateway.provider.streaming.StreamingSpeech;
import com.remond.speechgateway.provider.streaming.StreamingSpeechSettings;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
/** 内建模式的单路装配，外部提供方不经过厂商分派。 */
public final class SpeechBackendFactory implements AutoCloseable {
    private static final Duration BODY_TIMEOUT = Duration.ofSeconds(35);
    private static final Duration REALTIME_SETUP_TIMEOUT = Duration.ofSeconds(10);
    private static final int CASCADE_WORKERS = 8;
    private final SpeechSettings settings;
    private final ObjectMapper json;
    private final StreamingSpeech streaming;
    private final MossSpeech moss;
    private final LiveSettings live;
    private final LiveAudioClock liveAudio;
    private final AlibabaPcmSpeech liveTts;
    private final LunaOrderAgent liveAgent;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final HttpClient liveHttp;
    private final ThreadPoolExecutor turns;
    private final LiveClientDialogue.Workers liveClientWorkers;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "gateway-speech-deadline");
        thread.setDaemon(true);
        return thread;
    });

    public SpeechBackendFactory(SpeechSettings settings, ObjectMapper json) {
        this(null, settings, json, null, null, null, null);
    }

    public SpeechBackendFactory(String calledNumber, SpeechSettings settings, ObjectMapper json,
            StreamingSpeechSettings streamingSettings, MossSettings mossSettings,
            MeterRegistry registry, LiveSettings live) {
        this.settings = settings;
        this.json = json;
        boolean orderLookup = settings.mode() == SpeechSettings.Mode.ORDER_LOOKUP;
        this.streaming = orderLookup || settings.mode() == SpeechSettings.Mode.STREAMING_CASCADE
                ? new StreamingSpeech(streamingSettings, http, json, registry, orderLookup, calledNumber) : null;
        boolean interpret = settings.mode() == SpeechSettings.Mode.MOSS_INTERPRET;
        this.moss = interpret || settings.mode() == SpeechSettings.Mode.MOSS_REALTIME
                ? new MossSpeech(mossSettings, http, json, registry, interpret, calledNumber) : null;
        this.live = live;
        boolean client = settings.mode() == SpeechSettings.Mode.OPENAI_LIVE_CLIENT;
        int maxDelegations = CASCADE_WORKERS + 32;
        // At most one continuation can be queued per admitted delegation, including during worker handoff.
        turns = new ThreadPoolExecutor(CASCADE_WORKERS, CASCADE_WORKERS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(client ? maxDelegations : 32), task -> {
                    Thread thread = new Thread(task, "gateway-speech-turn");
                    thread.setDaemon(true);
                    return thread;
                });
        // A sentence that is ready to play must not queue behind unrelated model/TTS requests.
        liveClientWorkers = client ? new LiveClientDialogue.Workers(turns,
                new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(maxDelegations), task -> {
                    Thread thread = new Thread(task, "gateway-live-client-playback");
                    thread.setDaemon(true);
                    return thread;
                }), new Semaphore(maxDelegations)) : null;
        if (liveClientWorkers != null) {
            liveClientWorkers.playback().allowCoreThreadTimeOut(true);
        }
        boolean liveMode = client || settings.mode() == SpeechSettings.Mode.OPENAI_LIVE;
        if (liveMode) {
            live.validate();
        }
        liveAudio = liveMode ? new LiveAudioClock(registry == null ? Metrics.globalRegistry : registry,
                calledNumber == null ? "default" : calledNumber) : null;
        this.liveHttp = liveMode && live.officialEndpoint()
                && live.httpProxy() != null
                ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).proxy(live.proxySelector()).build()
                : http;
        liveAgent = client ? new LunaOrderAgent(live, settings.apiBase(), liveHttp, json) : null;
        liveTts = client ? new AlibabaPcmSpeech(streamingSettings, http, json, http.executor()
                .orElse(java.util.concurrent.ForkJoinPool.commonPool())) : null;
        turns.allowCoreThreadTimeOut(true);
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public SpeechBackend open(String sessionId, int sampleRate, SpeechBackend.Output output) {
        return open(sessionId, sampleRate, null, output);
    }

    public SpeechBackend open(String sessionId, int sampleRate, TranslationLanguages languages,
            SpeechBackend.Output output) {
        return switch (settings.mode()) {
            case EXTERNAL -> SpeechBackend.IDLE;
            case LOCAL_ECHO -> new SpeechBackend() {
                @Override public boolean usesTelephonePcm() { return true; }
                @Override public void accept(long generation, com.remond.speechgateway.media.PcmPacket packet) {
                    // 单源宽带也应能通过本地回声验证；经窄带处理的包不再带有此副本。
                    byte[] wide = packet.wide16();
                    if (wide == null) output.play(generation, packet.pcm16le(), packet.sampleRate());
                    else output.play(generation, wide, 16000);
                }
                @Override public void interrupt(long generation) {}
                @Override public void close() {}
            };
            case CASCADE -> new CascadeSpeechCall(sessionId, settings, http, json, turns, deadlines, BODY_TIMEOUT,
                    sampleRate, output);
            case REALTIME -> new RealtimeSpeechCall(settings, http, json, output, deadlines, REALTIME_SETUP_TIMEOUT);
            case ATD_CASCADE -> new AtdSpeechCall(AtdOptions.local(settings.instructions()), http, json, output);
            case STREAMING_CASCADE, ORDER_LOOKUP -> streaming.open(sessionId, output);
            case MOSS_REALTIME, MOSS_INTERPRET -> moss.open(output, languages);
            case OPENAI_LIVE, OPENAI_LIVE_CLIENT -> new LiveSpeechCall(live, liveHttp, json, output, deadlines,
                    liveAudio.assign(), REALTIME_SETUP_TIMEOUT, sessionId, liveAgent, liveTts, liveClientWorkers);
        };
    }

    public SpeechBackend openPlaybook(String calledNumber, String sessionId, SpeechBackend.Output output,
            PlaybookService playbooks) {
        var options = AtdOptions.local(settings.instructions());
        if (!options.javaControl()) throw new IllegalStateException("剧本分机只支持 Java 控制");
        return new AtdSpeechCall(options, http, json, output, playbooks.open(calledNumber, sessionId));
    }

    @Override
    public void close() {
        var cleanup = new com.remond.speechgateway.support.CleanupAccumulator();
        if (streaming != null) cleanup.attempt(streaming::close);
        if (liveTts != null) cleanup.attempt(liveTts::close);
        if (liveAudio != null) cleanup.attempt(liveAudio::close);
        cleanup.attempt(turns::shutdownNow);
        if (liveClientWorkers != null) cleanup.attempt(liveClientWorkers.playback()::shutdownNow);
        cleanup.attempt(deadlines::shutdownNow);
        if (liveHttp != http) cleanup.attempt(liveHttp::shutdownNow);
        cleanup.attempt(http::shutdownNow);
        cleanup.rethrowIfFailed();
    }
}
