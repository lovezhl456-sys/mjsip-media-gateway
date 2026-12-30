package com.remond.speechgateway.provider.moss;

import java.net.URI;
import com.remond.speechgateway.domain.TranslationLanguages;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("gateway.speech.moss")
public record MossSettings(URI url, URI interpretUrl, String apiKey, String model, String voiceId,
        String personaName, String personaPrompt, String instructions, int maxConnections) {

    void validate(boolean interpret) {
        URI address = interpret ? interpretUrl : url;
        if (address == null || address.getHost() == null || address.getRawQuery() != null
                || address.getRawUserInfo() != null || address.getRawFragment() != null
                || !("wss".equals(address.getScheme()) || isLocalFixture(address))) {
            throw new IllegalArgumentException(interpret ? "Invalid MOSS_INTERPRET_URL" : "Invalid MOSS_REALTIME_URL");
        }
        if (!isLocalFixture(address) && !present(apiKey)) {
            throw new IllegalArgumentException("Missing MOSS_API_KEY");
        }
        if (!present(model)) {
            throw new IllegalArgumentException("Missing MOSS_MODEL");
        }
        if (maxConnections < 1) {
            throw new IllegalArgumentException("MOSS_MAX_CONNECTIONS must be positive");
        }
        if (!interpret && (length(personaPrompt) > 8000 || length(instructions) > 16000)) {
            throw new IllegalArgumentException("MOSS persona prompt or instructions exceed API limits");
        }
    }

    private static boolean isLocalFixture(URI address) {
        return "ws".equals(address.getScheme()) && Set.of("127.0.0.1", "[::1]", "localhost").contains(address.getHost());
    }

    URI endpoint(boolean interpret, TranslationLanguages languages) {
        String query = "?model=" + URLEncoder.encode(model, StandardCharsets.UTF_8);
        if (!interpret) {
            return URI.create(url + query);
        }
        var pair = languages == null ? TranslationLanguages.DEFAULT : languages;
        query += "&source=" + pair.source() + "&target=" + pair.target();
        if (present(voiceId)) {
            query += "&voice=" + URLEncoder.encode(voiceId, StandardCharsets.UTF_8);
        }
        return URI.create(interpretUrl + query);
    }

    static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static int length(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    @Override
    public String toString() {
        return "MossSettings[model=" + model + ", maxConnections=" + maxConnections + "]";
    }
}
