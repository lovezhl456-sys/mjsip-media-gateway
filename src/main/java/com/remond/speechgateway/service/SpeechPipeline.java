package com.remond.speechgateway.service;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.provider.AsrProvider;
import com.remond.speechgateway.provider.EouProvider;
import com.remond.speechgateway.provider.StreamingInputProvider;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.BackendOpener;
import com.remond.speechgateway.provider.SpeechBackendProvider.Call;
import com.remond.speechgateway.provider.TenProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SpeechPipeline {

    private final ConcurrentHashMap<String, InputObservers> observers = new ConcurrentHashMap<>();
    private final MeterRegistry meters;

    private final List<StreamingInputProvider> providers;
    private final BackendOpener backendFactory;

    public SpeechPipeline(
            List<AsrProvider> asrProviders,
            List<EouProvider> eouProviders,
            List<TenProvider> tenProviders) {
        this(asrProviders, eouProviders, tenProviders, null);
    }

    public SpeechPipeline(List<AsrProvider> asr, List<EouProvider> eou, List<TenProvider> ten,
            BackendOpener backend) {
        this(asr, eou, ten, backend, Metrics.globalRegistry);
    }

    @Autowired
    public SpeechPipeline(
            List<AsrProvider> asrProviders,
            List<EouProvider> eouProviders,
            List<TenProvider> tenProviders,
            BackendOpener backendFactory, MeterRegistry meters) {
        this.meters = meters;
        this.backendFactory = backendFactory;
        List<StreamingInputProvider> combined = new ArrayList<>(
                asrProviders.size() + eouProviders.size() + tenProviders.size());
        combined.addAll(asrProviders);
        combined.addAll(eouProviders);
        combined.addAll(tenProviders);
        this.providers = List.copyOf(combined);
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output output) {
        return backendFactory == null ? SpeechBackend.IDLE : backendFactory.open(null, new Call(sessionId, sampleRate, null, output));
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, TranslationLanguages languages,
            SpeechBackend.Output output) {
        if (languages == null) {
            return openBackend(sessionId, sampleRate, output);
        }
        return backendFactory == null ? SpeechBackend.IDLE : backendFactory.open(null, new Call(sessionId, sampleRate, languages, output));
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, TranslationLanguages languages,
            String calledNumber, SpeechBackend.Output output) {
        if (calledNumber == null || backendFactory == null) {
            return openBackend(sessionId, sampleRate, languages, output);
        }
        return backendFactory.open(calledNumber, new Call(sessionId, sampleRate, languages, output));
    }

    public void onSessionStarted(String sessionId, int sampleRate) {
        if (providers.isEmpty()) return;
        var group = new InputObservers(sessionId, providers, meters);
        if (observers.putIfAbsent(sessionId, group) != null)
            throw new IllegalStateException("该会话的输入观察者尚未释放");
        try {
            group.open(sampleRate);
        } catch (RuntimeException | Error failure) {
            observers.remove(sessionId, group);
            throw failure;
        }
    }

    void observe(String sessionId, com.remond.speechgateway.diagnostics.signal.CallTrace.Leg trace) {
        var group = observers.get(sessionId);
        if (group != null) group.observe(trace);
    }

    public void onAudio(String sessionId, long generation, PcmPacket packet) {
        var group = observers.get(sessionId);
        if (group != null) group.audio(generation, packet);
    }

    public void onInterrupt(String sessionId, long generation, String reason) {
        onInterrupt(sessionId, generation, reason, true);
    }

    void onInterrupt(String sessionId, long generation, String reason, boolean discardInput) {
        var group = observers.get(sessionId);
        if (group != null) group.cut(generation, reason, discardInput);
    }

    void discardInput(String sessionId) {
        var group = observers.get(sessionId);
        if (group != null) group.discard();
    }

    public void onSessionClosed(String sessionId) {
        var group = observers.get(sessionId);
        if (group != null) group.close(() -> observers.remove(sessionId, group));
    }
}
