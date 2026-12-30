package com.remond.speechgateway.service;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.provider.AsrProvider;
import com.remond.speechgateway.provider.EouProvider;
import com.remond.speechgateway.provider.StreamingInputProvider;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.openai.SpeechBackendFactory;
import com.remond.speechgateway.provider.TenProvider;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SpeechPipeline {

    private static final Logger LOGGER = LoggerFactory.getLogger(SpeechPipeline.class);

    private final List<StreamingInputProvider> providers;
    private final SpeechBackendFactory backendFactory;

    public SpeechPipeline(
            List<AsrProvider> asrProviders,
            List<EouProvider> eouProviders,
            List<TenProvider> tenProviders) {
        this(asrProviders, eouProviders, tenProviders, null);
    }

    @Autowired
    public SpeechPipeline(
            List<AsrProvider> asrProviders,
            List<EouProvider> eouProviders,
            List<TenProvider> tenProviders,
            SpeechBackendFactory backendFactory) {
        this.backendFactory = backendFactory;
        List<StreamingInputProvider> combined = new ArrayList<>(
                asrProviders.size() + eouProviders.size() + tenProviders.size());
        combined.addAll(asrProviders);
        combined.addAll(eouProviders);
        combined.addAll(tenProviders);
        this.providers = List.copyOf(combined);
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output output) {
        return backendFactory == null ? SpeechBackend.IDLE : backendFactory.open(sessionId, sampleRate, output);
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, TranslationLanguages languages,
            SpeechBackend.Output output) {
        if (languages == null) {
            return openBackend(sessionId, sampleRate, output);
        }
        return backendFactory == null ? SpeechBackend.IDLE : backendFactory.open(sessionId, sampleRate, languages, output);
    }

    public SpeechBackend openBackend(String sessionId, int sampleRate, TranslationLanguages languages,
            String calledNumber, SpeechBackend.Output output) {
        if (calledNumber == null || backendFactory == null) {
            return openBackend(sessionId, sampleRate, languages, output);
        }
        return backendFactory.openRouted(calledNumber, sessionId, sampleRate, languages, output);
    }

    public void onSessionStarted(String sessionId, int sampleRate) {
        List<StreamingInputProvider> opened = new ArrayList<>(providers.size());
        try {
            for (StreamingInputProvider provider : providers) {
                opened.add(provider);
                provider.open(sessionId, sampleRate);
            }
        } catch (RuntimeException error) {
            for (int index = opened.size() - 1; index >= 0; index--) {
                try {
                    opened.get(index).close(sessionId);
                } catch (RuntimeException closeError) {
                    error.addSuppressed(closeError);
                }
            }
            throw error;
        }
    }

    public void onAudio(String sessionId, long generation, PcmPacket packet) {
        for (StreamingInputProvider provider : providers) {
            try {
                provider.accept(sessionId, generation, packet);
            } catch (RuntimeException error) {
                LOGGER.warn("语音输入 provider {} 处理音频失败，保留其他媒体链路",
                        provider.getClass().getName(), error);
            }
        }
    }

    public void onInterrupt(String sessionId, long generation, String reason) {
        for (StreamingInputProvider provider : providers) {
            try {
                provider.interrupt(sessionId, generation, reason);
            } catch (RuntimeException error) {
                LOGGER.warn("语音输入 provider {} 处理中断失败", provider.getClass().getName(), error);
            }
        }
    }

    public void onSessionClosed(String sessionId) {
        for (StreamingInputProvider provider : providers) {
            try {
                provider.close(sessionId);
            } catch (RuntimeException error) {
                LOGGER.warn("语音输入 provider {} 关闭失败", provider.getClass().getName(), error);
            }
        }
    }
}
