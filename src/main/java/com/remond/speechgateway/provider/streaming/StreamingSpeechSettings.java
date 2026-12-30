package com.remond.speechgateway.provider.streaming;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "gateway.speech.streaming")
public record StreamingSpeechSettings(URI tencentUrl, String tencentAppId, String tencentSecretId,
        String tencentSecretKey, URI aliyunUrl, URI aliyunTokenUrl, String aliyunAppKey, String aliyunAccessId,
        String aliyunAccessSecret, String aliyunVoice, URI replyBase, String replyBearerToken,
        @DefaultValue("12000") long aliyunSynthesisTimeoutMs) {

    @ConstructorBinding
    public StreamingSpeechSettings {
        if (aliyunSynthesisTimeoutMs <= 0) {
            throw new IllegalArgumentException("ALIYUN_NLS_SYNTHESIS_TIMEOUT_MS must be positive");
        }
    }

    public StreamingSpeechSettings(URI tencentUrl, String tencentAppId, String tencentSecretId,
            String tencentSecretKey, URI aliyunUrl, URI aliyunTokenUrl, String aliyunAppKey, String aliyunAccessId,
            String aliyunAccessSecret, String aliyunVoice, URI replyBase, String replyBearerToken) {
        this(tencentUrl, tencentAppId, tencentSecretId, tencentSecretKey, aliyunUrl, aliyunTokenUrl, aliyunAppKey,
                aliyunAccessId, aliyunAccessSecret, aliyunVoice, replyBase, replyBearerToken, 12_000);
    }

    void validate() {
        validate(false);
    }

    void validate(boolean localReply) {
        endpoint(tencentUrl, "wss", "ws", true, "TENCENT_ASR_URL");
        validateTts();
        if (!localReply) {
            endpoint(replyBase, "https", "http", false, "SPEECH_REPLY_RPC_BASE");
        }
        required(tencentAppId, "TENCENT_ASR_APP_ID");
        if (!tencentAppId.matches("[0-9]+")) {
            throw new IllegalArgumentException("TENCENT_ASR_APP_ID must be numeric");
        }
        required(tencentSecretId, "TENCENT_ASR_SECRET_ID");
        required(tencentSecretKey, "TENCENT_ASR_SECRET_KEY");
        if (replyBearerToken != null && replyBearerToken.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid SPEECH_REPLY_RPC_TOKEN");
        }
    }

    void validateTts() {
        endpoint(aliyunUrl, "wss", "ws", true, "ALIYUN_NLS_URL");
        endpoint(aliyunTokenUrl, "https", "http", true, "ALIYUN_NLS_TOKEN_URL");
        if (!aliyunTokenUrl.getRawPath().isEmpty() && !"/".equals(aliyunTokenUrl.getRawPath())) {
            throw new IllegalArgumentException("ALIYUN_NLS_TOKEN_URL must be a service root URL");
        }
        required(aliyunAppKey, "ALIYUN_NLS_APP_KEY");
        required(aliyunAccessId, "ALIYUN_AK_ID");
        required(aliyunAccessSecret, "ALIYUN_AK_SECRET");
        required(aliyunVoice, "ALIYUN_NLS_VOICE");
    }

    private static void required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + name);
        }
    }

    static String append(URI base, String path) {
        String value = base.toASCIIString();
        return (value.endsWith("/") ? value.substring(0, value.length() - 1) : value) + path;
    }

    private static void endpoint(URI uri, String secure, String cleartext, boolean loopbackOnly, String name) {
        if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        boolean loopback = Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost().toLowerCase(Locale.ROOT));
        boolean allowedCleartext = cleartext.equalsIgnoreCase(uri.getScheme()) && (!loopbackOnly || loopback);
        if (!secure.equalsIgnoreCase(uri.getScheme()) && !allowedCleartext) {
            throw new IllegalArgumentException("Invalid " + name);
        }
    }

    @Override
    public String toString() {
        return "StreamingSpeechSettings[credentials redacted]";
    }
}
