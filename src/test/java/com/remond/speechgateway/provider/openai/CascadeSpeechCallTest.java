package com.remond.speechgateway.provider.openai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CascadeSpeechCallTest {
    private static final byte[] TRANSCRIPT = "{\"text\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TTS_FRAME = new byte[960];

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>());
    private final ExecutorService httpThreads = Executors.newCachedThreadPool();
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final CountDownLatch releaseFixture = new CountDownLatch(1);
    private final CountDownLatch partialBodySent = new CountDownLatch(1);
    private final AtomicBoolean stallAsr = new AtomicBoolean();
    private final AtomicBoolean stallTts = new AtomicBoolean();
    private final AtomicBoolean queuedModelAudio = new AtomicBoolean();
    private final AtomicInteger interruptions = new AtomicInteger();
    private final AtomicInteger played = new AtomicInteger();
    private final AtomicReference<byte[]> ttsBody = new AtomicReference<>(TTS_FRAME);
    private final AtomicReference<byte[]> lastPlayback = new AtomicReference<>();
    private HttpServer server;

    @BeforeEach
    void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpThreads);
        server.createContext("/v1/audio/transcriptions", exchange -> respond(exchange, TRANSCRIPT, stallAsr));
        server.createContext("/v1/audio/speech", exchange -> respond(exchange, ttsBody.get(), stallTts));
        server.start();
    }

    @Test
    void sharedWorkersStartEightCallsBeforeQueueingTheNinth() throws Exception {
        CountDownLatch activeBatch = new CountDownLatch(8);
        CountDownLatch allRequests = new CountDownLatch(9);
        server.removeContext("/v1/audio/transcriptions");
        server.createContext("/v1/audio/transcriptions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                allRequests.countDown();
                activeBatch.countDown();
                try {
                    releaseFixture.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
                exchange.sendResponseHeaders(200, TRANSCRIPT.length);
                exchange.getResponseBody().write(TRANSCRIPT);
            }
        });
        var factory = new SpeechBackendFactory(settings(), new ObjectMapper());
        List<SpeechBackend> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 9; i++) {
                SpeechBackend call = factory.open("test-" + i, 8000, output());
                calls.add(call);
                speak(call);
            }
            assertThat(activeBatch.await(4, TimeUnit.SECONDS))
                    .as("ASR requests had not started for %d of the first 8 calls", activeBatch.getCount())
                    .isTrue();
            assertThat(allRequests.getCount()).isEqualTo(1);
            releaseFixture.countDown();
            assertThat(allRequests.await(4, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseFixture.countDown();
            calls.forEach(SpeechBackend::close);
            factory.close();
        }
    }

    @AfterEach
    void stopProvider() {
        releaseFixture.countDown();
        if (server != null) {
            server.stop(0);
        }
        httpThreads.shutdownNow();
        workers.shutdownNow();
        deadlines.shutdownNow();
    }

    @Test
    void stalledAsrBodyReleasesWorkerAndNextUtteranceStillWorks() throws Exception {
        stallAsr.set(true);
        try (CascadeSpeechCall call = openCall()) {
            speak(call);
            awaitPartialReplyAndWorker();
            assertThat(played.get()).isZero();
            assertThat(call.status()).isEqualTo(SpeechStatus.degraded("asr_failed"));
            speak(call);
            awaitWorker();
            assertThat(played.get()).isEqualTo(1);
            assertThat(call.status()).isEqualTo(SpeechStatus.READY);
        }
    }

    @Test
    void stalledTtsBodyReleasesWorkerAfterPlayingItsFirstFrame() throws Exception {
        stallTts.set(true);
        try (CascadeSpeechCall call = openCall()) {
            speak(call);
            awaitPartialReplyAndWorker();
            assertThat(played.get()).isEqualTo(1);
            assertThat(call.status()).isEqualTo(SpeechStatus.degraded("tts_failed"));
            speak(call);
            awaitWorker();
            assertThat(played.get()).isEqualTo(2);
            assertThat(call.status()).isEqualTo(SpeechStatus.READY);
        }
    }

    @Test
    void callerSpeechInterruptsQueuedAudioAfterTheTtsWorkerReturns() throws Exception {
        try (CascadeSpeechCall call = openCall()) {
            speak(call);
            awaitWorker();
            assertThat(played).hasValue(1);

            queuedModelAudio.set(true);
            byte[] voice = new byte[320];
            Arrays.fill(voice, (byte) 32);
            call.accept(1, new PcmPacket(voice, 8000, 0));

            assertThat(interruptions).hasValue(1);
        }
    }

    @Test
    void finalPartialPcmFramePreservesSamplesAndPadsOnlyTheRemainder() throws Exception {
        byte[] speech = new byte[964];
        byte[] tail = {0x12, 0x34, 0x56, 0x78};
        System.arraycopy(tail, 0, speech, 960, tail.length);
        ttsBody.set(speech);
        try (CascadeSpeechCall call = openCall()) {
            speak(call);
            awaitWorker();
            assertThat(played.get()).isEqualTo(2);
            assertThat(lastPlayback.get()).isEqualTo(Arrays.copyOf(tail, 960));
        }
    }

    @Test
    void hangingUpRemovesCancelledTurnsFromTheSharedWorkerQueue() throws Exception {
        CountDownLatch releaseWorker = new CountDownLatch(1);
        var blocker = workers.submit(() -> {
            releaseWorker.await();
            return null;
        });
        try {
            try (CascadeSpeechCall abandoned = openCall()) {
                speak(abandoned);
                assertThat(workers.getQueue()).hasSize(1);
            }
            assertThat(workers.getQueue()).isEmpty();
            try (CascadeSpeechCall next = openCall()) {
                speak(next);
                releaseWorker.countDown();
                blocker.get(4, TimeUnit.SECONDS);
                awaitWorker();
                assertThat(played.get()).isEqualTo(1);
            }
        } finally {
            releaseWorker.countDown();
        }
    }

    @Test
    void businessRepliesCanDistinguishIdenticalTextAcrossCallsAndTurns() throws Exception {
        List<ReplyRequest> requests = new CopyOnWriteArrayList<>();
        server.createContext("/business-reply", exchange -> {
            try (exchange) {
                requests.add(new ReplyRequest(exchange.getRequestHeaders().getFirst("X-Gateway-Session-Id"),
                        exchange.getRequestHeaders().getFirst("X-Gateway-Turn-Id"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                exchange.sendResponseHeaders(200, TRANSCRIPT.length);
                exchange.getResponseBody().write(TRANSCRIPT);
            }
        });
        URI replyEndpoint = settings().apiBase().resolve("/business-reply");
        SpeechSettings withReply = settings(replyEndpoint);
        try (CascadeSpeechCall first = openCall("first", withReply);
             CascadeSpeechCall second = openCall("second", withReply)) {
            speak(first);
            speak(second);
            awaitWorker();
            speak(first);
            awaitWorker();

            assertThat(requests).extracting(ReplyRequest::sessionId).containsExactly("first", "second", "first");
            assertThat(requests).extracting(ReplyRequest::turnId).allMatch(id -> id != null && !id.isBlank())
                    .doesNotHaveDuplicates();
            assertThat(requests).extracting(ReplyRequest::json).containsOnly("{\"text\":\"hello\"}");
        }
    }

    private record ReplyRequest(String sessionId, String turnId, String json) {}

    private void awaitPartialReplyAndWorker() throws Exception {
        assertThat(partialBodySent.await(4, TimeUnit.SECONDS)).isTrue();
        awaitWorker();
    }

    private void awaitWorker() throws Exception {
        // Queued behind the turn. The fixture does not finish writing until test teardown.
        workers.submit(() -> {}).get(4, TimeUnit.SECONDS);
    }

    private void respond(HttpExchange exchange, byte[] content, AtomicBoolean stall) throws IOException {
        try (exchange) {
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            boolean partial = stall.getAndSet(false);
            exchange.sendResponseHeaders(200, content.length + (partial ? 10 : 0));
            exchange.getResponseBody().write(content);
            exchange.getResponseBody().flush();
            if (partial) {
                partialBodySent.countDown();
                try {
                    releaseFixture.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private CascadeSpeechCall openCall() {
        return openCall("test", settings());
    }

    private CascadeSpeechCall openCall(String sessionId, SpeechSettings settings) {
        return new CascadeSpeechCall(sessionId, settings, HttpClient.newHttpClient(), new ObjectMapper(), workers,
                deadlines, Duration.ofMillis(750), 8000, output());
    }

    private SpeechSettings settings() {
        return settings(null);
    }

    private SpeechSettings settings(URI replyEndpoint) {
        return new SpeechSettings(SpeechSettings.Mode.CASCADE,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"),
                null, null, "test", "test", null, "test", replyEndpoint, "");
    }

    private SpeechBackend.Output output() {
        return new SpeechBackend.Output() {
            @Override public void play(long generation, byte[] pcm, int sampleRate) {
                lastPlayback.set(pcm);
                played.incrementAndGet();
            }
            @Override public boolean hasQueuedModelAudio(long generation) { return queuedModelAudio.get(); }
            @Override public void transcript(long generation, String text) {}
            @Override public long interrupt(String reason) {
                interruptions.incrementAndGet();
                return 2;
            }
        };
    }

    private static void speak(SpeechBackend call) {
        byte[] voice = new byte[320];
        Arrays.fill(voice, (byte) 32);
        PcmPacket voiced = new PcmPacket(voice, 8000, 0);
        PcmPacket silent = new PcmPacket(new byte[320], 8000, 0);
        for (int i = 0; i < 8; i++) {
            call.accept(1, voiced);
        }
        for (int i = 0; i < 20; i++) {
            call.accept(1, silent);
        }
    }
}
