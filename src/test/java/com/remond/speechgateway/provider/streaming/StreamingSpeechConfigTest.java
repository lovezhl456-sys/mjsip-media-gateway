package com.remond.speechgateway.provider.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StreamingSpeechConfigTest {
    @Test
    void redactsCloudCredentialsFromSettingsString() {
        var config = settings(URI.create("https://nls-meta.cn-shanghai.aliyuncs.com/"),
                URI.create("https://reply.example.test"));
        assertFalse(config.toString().contains("my_access_key_secret"));
    }

    @Test
    void validatesCredentialsAndEndpointsWhenCloudModeIsSelected() {
        var token = URI.create("https://nls-meta.cn-shanghai.aliyuncs.com/");
        var local = URI.create("http://127.0.0.1:8080");
        settings(token, local).validate();
        settings(token, URI.create("http://reply.internal")).validate();
        assertThrows(IllegalArgumentException.class, () -> settings(token, null).validate());
        assertThrows(IllegalArgumentException.class,
                () -> settings(token, URI.create("ftp://reply.internal")).validate());
        assertThrows(IllegalArgumentException.class,
                () -> settings(URI.create("http://nls-meta.cn-shanghai.aliyuncs.com"), local).validate());
        var config = new StreamingSpeechSettings(URI.create("wss://asr.cloud.tencent.com/asr/v2"), "",
                "", "", URI.create("wss://nls-gateway-cn-beijing.aliyuncs.com/ws/v1"), token, "", "",
                "", "xiaoyun", local, "");
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    void cachesValidTokensAndSharesARefreshBeforeExpiry() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var refreshing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            int number = calls.incrementAndGet();
            try (exchange) {
                if (number == 2) {
                    refreshing.countDown();
                    if (!release.await(3, TimeUnit.SECONDS)) {
                        throw new IOException("Test did not release token refresh");
                    }
                }
                long expiresAt = Instant.now().plusSeconds(number == 1 ? 60 : 3600).getEpochSecond();
                byte[] body = ("{\"Token\":{\"Id\":\"token-" + number + "\",\"ExpireTime\":" + expiresAt + "}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        URI local = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        try (var cache = new NlsTokenCache(settings(local, local), new ObjectMapper(), ForkJoinPool.commonPool())) {
            assertEquals("token-1", cache.get().get(3, TimeUnit.SECONDS));
            var requests = new ArrayList<CompletableFuture<String>>();
            requests.add(cache.get());
            assertTrue(refreshing.await(3, TimeUnit.SECONDS));
            for (int i = 0; i < 8; i++) {
                requests.add(cache.get());
            }
            release.countDown();
            for (var request : requests) {
                assertEquals("token-2", request.get(3, TimeUnit.SECONDS));
            }
            assertEquals("token-2", cache.get().get(3, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    private static StreamingSpeechSettings settings(URI token, URI reply) {
        return new StreamingSpeechSettings(URI.create("wss://asr.cloud.tencent.com/asr/v2"), "12345",
                "fixture-id", "fixture-secret", URI.create("wss://nls-gateway-cn-beijing.aliyuncs.com/ws/v1"), token,
                "fixture-app", "my_access_key_id", "my_access_key_secret", "xiaoyun", reply, "");
    }
}
