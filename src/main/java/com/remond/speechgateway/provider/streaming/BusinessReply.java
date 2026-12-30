package com.remond.speechgateway.provider.streaming;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

final class BusinessReply {
    private static final Duration RPC_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_LINE = 16 * 1024;
    private static final int MAX_STREAM_BYTES = 64 * 1024;
    private static final int MAX_CHARACTERS = 200;
    private final StreamingSpeechSettings settings;
    private final HttpClient http;
    private final ObjectMapper json;
    private final Predicate<Runnable> dispatch;
    private final Events events;
    private final String turnId;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private CompletableFuture<?> request;
    private Flow.Subscription stream;
    private boolean stopped;
    private boolean sourceDone;
    private int characters;
    private int receivedBytes;

    BusinessReply(StreamingSpeechSettings settings, HttpClient http, ObjectMapper json,
            Predicate<Runnable> dispatch, String turnId, Events events) {
        this.settings = settings;
        this.http = http;
        this.json = json;
        this.dispatch = dispatch;
        this.turnId = turnId;
        this.events = events;
    }

    void start(String sessionId, long generation, String text) {
        var exchange = rpc(turnId, "speech.reply.start",
                Map.of("turnId", turnId, "sessionId", sessionId, "generation", generation, "text", text));
        request = exchange;
        exchange.whenComplete((response, error) -> dispatch.test(() -> {
            if (stopped) {
                return;
            }
            if (error != null || !accepted(response)) {
                events.failed("reply_rpc_failed");
                return;
            }
            events.accepted();
            openStream();
        }));
    }

    private boolean accepted(HttpResponse<byte[]> response) {
        if (response.statusCode() != 200) {
            return false;
        }
        try {
            JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
            return "2.0".equals(body.path("jsonrpc").asText()) && body.path("id").isTextual()
                    && turnId.equals(body.path("id").asText()) && !body.has("error")
                    && body.path("result").path("accepted").isBoolean()
                    && body.path("result").path("accepted").booleanValue();
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    private void openStream() {
        var get = builder("/v1/speech/replies/" + turnId + "/stream")
                .header("Accept", "application/x-ndjson").timeout(STREAM_TIMEOUT).GET().build();
        var exchange = http.sendAsync(get, HttpResponse.BodyHandlers.ofPublisher());
        request = exchange;
        exchange.whenComplete((response, error) -> {
            if (!dispatch.test(() -> {
                if (error != null) {
                    if (!stopped) {
                        events.failed("reply_stream_failed");
                    }
                    return;
                }
                String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
                boolean valid = response.statusCode() == 200 && "application/x-ndjson".equalsIgnoreCase(type);
                response.body().subscribe(new TextSubscriber(valid && !stopped));
                if (!valid && !stopped) {
                    events.failed("reply_stream_failed");
                }
            }) && response != null) {
                response.body().subscribe(new TextSubscriber(false));
            }
        });
    }

    void cancel() {
        if (stopped) {
            return;
        }
        stopped = true;
        if (stream != null) {
            stream.cancel();
        }
        if (request != null) {
            request.cancel(true);
        }
        var cancellation = rpc(UUID.randomUUID().toString(), "speech.reply.cancel", Map.of("turnId", turnId));
        CompletableFuture.delayedExecutor(RPC_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> cancellation.cancel(true));
    }

    private CompletableFuture<HttpResponse<byte[]>> rpc(String id, String method, Map<String, ?> params) {
        byte[] body;
        try {
            body = json.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
        } catch (JsonProcessingException error) {
            return CompletableFuture.failedFuture(error);
        }
        return http.sendAsync(builder("/v1/speech/rpc").timeout(RPC_TIMEOUT)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), info -> new LimitedHttpBody());
    }

    private HttpRequest.Builder builder(String path) {
        var builder = HttpRequest.newBuilder(URI.create(StreamingSpeechSettings.append(settings.replyBase(), path)));
        if (settings.replyBearerToken() != null && !settings.replyBearerToken().isBlank()) {
            builder.header("Authorization", "Bearer " + settings.replyBearerToken());
        }
        return builder;
    }

    private void consume(List<ByteBuffer> buffers) {
        for (ByteBuffer buffer : buffers) {
            while (buffer.hasRemaining() && !sourceDone && !stopped) {
                if (++receivedBytes > MAX_STREAM_BYTES) {
                    events.failed("reply_stream_too_large");
                    return;
                }
                int value = buffer.get() & 255;
                if (value == '\n') {
                    parseLine();
                } else if (line.size() == MAX_LINE) {
                    events.failed("reply_line_too_large");
                } else {
                    line.write(value);
                }
            }
        }
        if (!sourceDone && !stopped) {
            stream.request(1);
        }
    }

    private void parseLine() {
        byte[] bytes = line.toByteArray();
        line.reset();
        if (bytes.length == 0 || (bytes.length == 1 && bytes[0] == '\r')) {
            return;
        }
        try {
            JsonNode message = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            events.activity();
            switch (message.path("type").asText()) {
                case "delta" -> acceptDelta(message.path("text"));
                case "done" -> {
                    sourceDone = true;
                    stream.cancel();
                    events.done();
                }
                case "error" -> events.failed("reply_business_error");
                default -> events.failed("reply_stream_protocol");
            }
        } catch (IOException | RuntimeException error) {
            events.failed("reply_stream_protocol");
        }
    }

    private void acceptDelta(JsonNode text) {
        if (!text.isTextual()) {
            events.failed("reply_stream_protocol");
            return;
        }
        String value = text.textValue();
        characters += value.codePointCount(0, value.length());
        if (characters > MAX_CHARACTERS) {
            events.failed("reply_text_too_long");
        } else if (!value.isEmpty()) {
            events.delta(value);
        }
    }

    private final class TextSubscriber implements Flow.Subscriber<List<ByteBuffer>> {
        private final boolean valid;

        private TextSubscriber(boolean valid) {
            this.valid = valid;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (!valid || !dispatch.test(() -> {
                if (stopped) {
                    subscription.cancel();
                } else {
                    stream = subscription;
                    events.activity();
                    subscription.request(1);
                }
            })) {
                subscription.cancel();
            }
        }

        @Override
        public void onNext(List<ByteBuffer> data) {
            dispatch.test(() -> consume(data));
        }

        @Override
        public void onError(Throwable error) {
            dispatch.test(() -> {
                if (!stopped && !sourceDone) {
                    events.failed("reply_stream_failed");
                }
            });
        }

        @Override
        public void onComplete() {
            dispatch.test(() -> {
                if (!stopped && !sourceDone && line.size() > 0) {
                    parseLine();
                }
                if (!stopped && !sourceDone) {
                    events.failed("reply_stream_eof");
                }
            });
        }
    }

    interface Events {
        void accepted();
        void activity();
        void delta(String text);
        void done();
        void failed(String reason);
    }
}
