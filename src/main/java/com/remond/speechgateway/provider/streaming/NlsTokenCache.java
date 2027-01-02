package com.remond.speechgateway.provider.streaming;

import com.aliyuncs.AcsRequest;
import com.aliyuncs.CommonRequest;
import com.aliyuncs.DefaultAcsClient;
import com.aliyuncs.http.FormatType;
import com.aliyuncs.http.HttpUtil;
import com.aliyuncs.http.MethodType;
import com.aliyuncs.http.ProtocolType;
import com.aliyuncs.profile.DefaultProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

final class NlsTokenCache implements AutoCloseable {
    private static final String REGION = "cn-shanghai";
    private final StreamingSpeechSettings settings;
    private final DefaultAcsClient client;
    private final ObjectMapper json;
    private final Executor worker;
    private Token token;
    private CompletableFuture<String> pending;

    NlsTokenCache(StreamingSpeechSettings settings, ObjectMapper json, Executor worker) {
        this.settings = settings;
        this.json = json;
        this.worker = worker;
        var profile = DefaultProfile.getProfile(REGION, settings.aliyunAccessId(), settings.aliyunAccessSecret());
        HttpUtil.setIsHttpDebug(false);
        client = new DefaultAcsClient(profile) {
            @Override
            @SuppressWarnings("rawtypes") // 上游签名是原始 AcsRequest，改为通配类型无法覆写。
            public void doActionWithIgnoreSSL(AcsRequest request, boolean ignore) {
                request.setIgnoreSSLCerts(false);
            }
        };
        client.setAutoRetry(false);
    }

    synchronized CompletableFuture<String> get() {
        Instant now = Instant.now();
        if (token != null && token.expires().isAfter(now.plusSeconds(120))) {
            return CompletableFuture.completedFuture(token.value());
        }
        if (pending != null) {
            return pending;
        }
        var result = new CompletableFuture<String>();
        pending = result;
        try {
            worker.execute(() -> finish(result, requestToken()));
        } catch (RejectedExecutionException overloaded) {
            finish(result, null);
        }
        return result;
    }

    private Token requestToken() {
        var uri = settings.aliyunTokenUrl();
        var request = new CommonRequest();
        request.setSysDomain(uri.getRawAuthority());
        request.setSysProtocol("https".equalsIgnoreCase(uri.getScheme()) ? ProtocolType.HTTPS : ProtocolType.HTTP);
        request.setSysMethod(MethodType.GET);
        request.setSysVersion("2019-02-28");
        request.setSysAction("CreateToken");
        request.setSysAccept(FormatType.JSON);
        request.setSysConnectTimeout(2000);
        request.setSysReadTimeout(3000);
        request.putQueryParameter("RegionId", REGION);
        try {
            var response = client.getCommonResponse(request);
            JsonNode parsed = json.readTree(response.getData()).path("Token");
            String value = parsed.path("Id").asText("");
            Instant expires = Instant.ofEpochSecond(parsed.path("ExpireTime").asLong());
            return !value.isBlank() && expires.isAfter(Instant.now()) ? new Token(value, expires) : null;
        } catch (Exception ignored) {
            // Provider responses may contain credentials. Report only the failure category.
            return null;
        }
    }

    private void finish(CompletableFuture<String> result, Token refreshed) {
        Token valid;
        synchronized (this) {
            if (refreshed != null) {
                token = refreshed;
            }
            valid = token;
            pending = null;
        }
        if (valid != null && valid.expires().isAfter(Instant.now())) {
            result.complete(valid.value());
        } else {
            result.completeExceptionally(new IOException("NLS token unavailable"));
        }
    }

    @Override
    public void close() {
        client.shutdown();
    }

    private record Token(String value, Instant expires) {}
}
