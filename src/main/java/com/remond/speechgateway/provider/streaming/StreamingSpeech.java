package com.remond.speechgateway.provider.streaming;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 服务拥有通话注册表及共享资源。先取消通话，再归还各 SDK 的工作池。 */
public final class StreamingSpeech implements AutoCloseable {
    private final Set<StreamingSpeechCall> calls = ConcurrentHashMap.newKeySet();
    private final StreamingResources resources;
    private boolean closed;

    public StreamingSpeech(StreamingSpeechSettings settings, HttpClient http, ObjectMapper json,
            MeterRegistry metrics, boolean orderLookup) {
        this(settings, http, json, metrics, orderLookup, null);
    }

    public StreamingSpeech(StreamingSpeechSettings settings, HttpClient http, ObjectMapper json,
            MeterRegistry metrics, boolean orderLookup, String calledNumber) {
        resources = new StreamingResources(settings, http, json, metrics, orderLookup, calledNumber);
        metrics.gauge("speech.gateway.streaming.calls", resources.metricTags(), calls, Set::size);
    }

    public synchronized SpeechBackend open(String sessionId, SpeechBackend.Output output) {
        if (closed) throw new IllegalStateException("Streaming speech is closed");
        var call = new StreamingSpeechCall(resources, sessionId, output, calls::remove);
        calls.add(call);
        try {
            call.start();
            return call;
        } catch (RuntimeException | Error failure) {
            calls.remove(call);
            try { call.close(); }
            catch (RuntimeException | Error cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        var cleanup = new CleanupAccumulator();
        for (var call : calls) cleanup.attempt(call::close);
        cleanup.attempt(resources::close);
        cleanup.rethrowIfFailed();
    }
}
