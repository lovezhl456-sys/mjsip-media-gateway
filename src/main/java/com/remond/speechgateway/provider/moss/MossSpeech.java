package com.remond.speechgateway.provider.moss;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.net.http.HttpClient;
import java.util.concurrent.Semaphore;

public final class MossSpeech {
    private final MossSettings settings;
    private final HttpClient http;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Semaphore slots;
    private final boolean interpret;

    public MossSpeech(MossSettings settings, HttpClient http, ObjectMapper json, MeterRegistry metrics,
            boolean interpret) {
        this(settings, http, json, metrics, interpret, null);
    }

    public MossSpeech(MossSettings settings, HttpClient http, ObjectMapper json, MeterRegistry metrics,
            boolean interpret, String calledNumber) {
        settings.validate(interpret);
        this.interpret = interpret;
        this.settings = settings;
        this.http = http;
        this.json = json;
        this.metrics = metrics;
        slots = new Semaphore(settings.maxConnections());
        Tags tags = calledNumber == null ? Tags.empty() : Tags.of("called_number", calledNumber);
        metrics.gauge("speech.gateway.moss.connections", tags, slots,
                value -> settings.maxConnections() - value.availablePermits());
    }

    public SpeechBackend open(SpeechBackend.Output output, TranslationLanguages languages) {
        if (!slots.tryAcquire()) {
            metrics.counter("speech.gateway.moss.closed", "reason", "moss_capacity").increment();
            return AtCapacity.INSTANCE;
        }
        try {
            return new MossSpeechCall(settings, http, json, metrics, output, slots::release, interpret, languages);
        } catch (RuntimeException | Error error) {
            slots.release();
            throw error;
        }
    }

    private enum AtCapacity implements SpeechBackend {
        INSTANCE;

        @Override public void accept(long generation, PcmPacket packet) {}
        @Override public void interrupt(long generation) {}
        @Override public void close() {}
        @Override public boolean allowsExternalPlaybackControl() { return false; }
        @Override public SpeechStatus status() { return SpeechStatus.unavailable("moss_capacity"); }
    }
}
