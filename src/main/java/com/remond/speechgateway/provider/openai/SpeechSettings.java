package com.remond.speechgateway.provider.openai;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway.speech")
public record SpeechSettings(Mode mode, URI apiBase, URI realtimeUrl, String apiKey, String asrModel,
        String ttsModel, String realtimeModel, String voice, URI replyUrl, String instructions) {

    public enum Mode { EXTERNAL, LOCAL_ECHO, CASCADE, REALTIME, STREAMING_CASCADE, ATD_CASCADE, ORDER_LOOKUP,
        MOSS_REALTIME, MOSS_INTERPRET, OPENAI_LIVE, OPENAI_LIVE_CLIENT }

    public SpeechSettings {
        if (mode == null) {
            mode = Mode.EXTERNAL;
        }
        if (mode == Mode.CASCADE) {
            requireEndpoint(apiBase, "http", "https");
            requireCredentialForOpenAi(apiBase, apiKey);
            requireSetting(asrModel, "ASR_MODEL");
            requireSetting(ttsModel, "TTS_MODEL");
        }
        if (mode == Mode.REALTIME) {
            requireEndpoint(realtimeUrl, "ws", "wss");
            requireCredentialForOpenAi(realtimeUrl, apiKey);
            requireSetting(realtimeModel, "REALTIME_MODEL");
        }
        if (mode == Mode.CASCADE || mode == Mode.REALTIME) {
            requireSetting(voice, "SPEECH_VOICE");
        }
        if (replyUrl != null) {
            requireEndpoint(replyUrl, "http", "https");
        }
    }

    private static void requireEndpoint(URI uri, String localScheme, String secureScheme) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || !(localScheme.equalsIgnoreCase(uri.getScheme()) || secureScheme.equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("Invalid speech service endpoint for " + localScheme);
        }
    }

    private static void requireCredentialForOpenAi(URI endpoint, String key) {
        if ("api.openai.com".equalsIgnoreCase(endpoint.getHost())) {
            requireSetting(key, "SPEECH_API_KEY");
        }
    }

    private static void requireSetting(String value, String variable) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + variable);
        }
    }
}
