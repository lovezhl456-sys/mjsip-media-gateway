package com.remond.speechgateway.provider.streaming;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.net.http.HttpClient;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** SDK 池、令牌和度量由服务持有，通话结束只归还自己的任务。 */
final class StreamingResources implements AutoCloseable {
    static final int RATE = 8000;
    static final int PCM_FRAME = RATE * 2 / 50;
    private final StreamingSpeechSettings settings;
    private final HttpClient http;
    private final ObjectMapper json;
    private final NlsTokenCache tokens;
    private final TencentSpeechClient tencent;
    private final MeterRegistry metrics;
    private final Tags metricTags;
    private final Counter rtpFrames;
    private final boolean orderLookup;
    private final AtomicInteger activeReplies = new AtomicInteger();
    private final ThreadPoolExecutor asrWorkers = sdkPool("asr-open", 16, 64);
    private final ThreadPoolExecutor synthesisWorkers = sdkPool("tts-open", 16, 64);
    private final ThreadPoolExecutor asrClosers = sdkPool("asr-close", 4, 16);
    private final ThreadPoolExecutor tokenWorker = sdkPool("tts-token", 1, 1);

    StreamingResources(StreamingSpeechSettings settings, HttpClient http, ObjectMapper json,
            MeterRegistry metrics, boolean orderLookup, String calledNumber) {
        settings.validate(orderLookup);
        this.orderLookup = orderLookup;
        this.settings = settings;
        this.http = http;
        this.json = json;
        this.tokens = new NlsTokenCache(settings, json, tokenWorker);
        this.tencent = new TencentSpeechClient(http, settings);
        this.metrics = metrics;
        metricTags = calledNumber == null ? Tags.empty() : Tags.of("called_number", calledNumber);
        rtpFrames = metrics.counter("speech.gateway.streaming.rtp.frames", metricTags);
        metrics.gauge("speech.gateway.streaming.replies", metricTags, activeReplies);
        registerPool("asr_open", asrWorkers);
        registerPool("asr_close", asrClosers);
        registerPool("tts_open", synthesisWorkers);
        registerPool("tts_token", tokenWorker);
    }

    boolean isOrderLookup() {
        return orderLookup;
    }

    Tags metricTags() { return metricTags; }

    void replyOpened() {
        activeReplies.incrementAndGet();
    }

    void replyClosed() {
        activeReplies.decrementAndGet();
    }

    void count(String event) {
        metrics.counter("speech.gateway.streaming.events", metricTags.and("event", event)).increment();
    }

    void frameTransmitted() {
        rtpFrames.increment();
    }

    void elapsed(String stage, long nanos) {
        metrics.timer("speech.gateway.streaming.latency", metricTags.and("stage", stage))
                .record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    StreamingSpeechSettings settings() {
        return settings;
    }

    HttpClient http() {
        return http;
    }

    ObjectMapper json() {
        return json;
    }

    NlsTokenCache tokens() {
        return tokens;
    }

    TencentSpeechClient tencent() {
        return tencent;
    }

    Future<?> openRecognition(Runnable action) {
        return submitCancelable(asrWorkers, action);
    }

    Future<?> openSynthesis(Runnable action) {
        return submitCancelable(synthesisWorkers, action);
    }

    void stopRecognition(Runnable action) {
        asrClosers.execute(action);
    }

    private void registerPool(String stage, ThreadPoolExecutor pool) {
        Tags tags = metricTags.and("stage", stage);
        metrics.gauge("speech.gateway.streaming.sdk.active", tags, pool, ThreadPoolExecutor::getActiveCount);
        metrics.gauge("speech.gateway.streaming.sdk.queued", tags, pool, worker -> worker.getQueue().size());
    }

    private static ThreadPoolExecutor sdkPool(String name, int threads, int queueSize) {
        var pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize), task -> {
                    var thread = new Thread(task, "gateway-streaming-" + name);
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static Future<?> submitCancelable(ThreadPoolExecutor pool, Runnable action) {
        var task = new FutureTask<Void>(action, null) {
            @Override
            protected void done() {
                if (isCancelled()) {
                    pool.remove(this);
                }
            }
        };
        pool.execute(task);
        return task;
    }

    @Override
    public void close() {
        var cleanup = new CleanupAccumulator();
        cleanup.attempt(asrWorkers::shutdown);
        cleanup.attempt(asrClosers::shutdown);
        cleanup.attempt(synthesisWorkers::shutdown);
        cleanup.attempt(tokenWorker::shutdown);
        cleanup.attempt(tokens::close);
        cleanup.attempt(tencent::shutdown);
        cleanup.rethrowIfFailed();
    }
}
