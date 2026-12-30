package com.remond.speechgateway.provider.streaming;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StreamingSpeechGenerationTest {
    @ParameterizedTest
    @ValueSource(longs = {2, 3})
    void asyncCutKeepsOnlyFramesFromTheLatestRequestedGeneration(long latest) throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            var release = pauseLoop(call);
            try {
                fixture.packets.clear();
                call.accept(1, frame(11));
                call.interrupt(2);
                if (latest == 3) {
                    call.accept(2, frame(22));
                    call.interrupt(3);
                }
                call.accept(latest, frame(31));
                call.accept(latest, frame(32));
                release.countDown();

                assertArrayEquals(asrPacket(31, 32), fixture.takePacket());
                assertEquals(SpeechStatus.READY, call.status());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void cutWhileTheSdkWritesKeepsNewFramesInTheNextPacketAndFiltersOldResults() throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            var releaseLoop = pauseLoop(call);
            var enteredWrite = new CountDownLatch(1);
            var releaseWrite = new CountDownLatch(1);
            try {
                fixture.packets.clear();
                fixture.duringNextWrite.set(() -> {
                    enteredWrite.countDown();
                    waitForRelease(releaseWrite);
                });
                call.accept(1, frame(11));
                releaseLoop.countDown();
                assertTrue(enteredWrite.await(2, TimeUnit.SECONDS));
                assertArrayEquals(asrPacket(11), fixture.takePacket());
                long boundary = 200L * fixture.packetCount.get();

                CompletableFuture.runAsync(() -> {
                    call.interrupt(2);
                    call.accept(2, frame(21));
                    call.accept(2, frame(22));
                }).get(1, TimeUnit.SECONDS);
                releaseWrite.countDown();
                assertArrayEquals(asrPacket(21, 22), fixture.takePacket());

                fixture.finalResult(0, boundary - 20, boundary, "旧句");
                fixture.finalResult(1, boundary, boundary + 40, "新句");
                verify(fixture.output, timeout(1000)).transcript(2, "新句");
                verify(fixture.output, never()).transcript(anyLong(), eq("旧句"));
            } finally {
                releaseLoop.countDown();
                releaseWrite.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyLaterSentenceDoesNotSupersedeAnEarlierFinal(boolean emptyFirst) throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            fixture.begin(0, 0);
            fixture.begin(1, 900);
            if (emptyFirst) {
                fixture.finalResult(1, 900, 940, "");
            }
            fixture.finalResult(0, 0, 300, "有效请求");
            if (!emptyFirst) {
                drainCallbacks(call);
                verify(fixture.output, never()).transcript(anyLong(), anyString());
                verify(fixture.http, never()).sendAsync(any(), any());
                fixture.finalResult(1, 900, 940, "");
            }
            fixture.finalResult(0, 0, 300, "有效请求");
            fixture.finalResult(1, 900, 940, "");
            drainCallbacks(call);

            verify(fixture.output).transcript(1, "有效请求");
            verify(fixture.output, times(1)).transcript(anyLong(), anyString());
            verify(fixture.http, times(1)).sendAsync(any(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNewerValidFinalSupersedesTheOlderCandidate(boolean newestFirst) throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            fixture.begin(1, 900);
            if (newestFirst) {
                fixture.finalResult(1, 900, 1200, "新请求");
            }
            fixture.finalResult(0, 0, 300, "旧请求");
            if (!newestFirst) {
                drainCallbacks(call);
                verify(fixture.output, never()).transcript(anyLong(), anyString());
                fixture.finalResult(1, 900, 1200, "新请求");
            }
            drainCallbacks(call);

            verify(fixture.output).transcript(1, "新请求");
            verify(fixture.output, times(1)).transcript(anyLong(), anyString());
            verify(fixture.http, times(1)).sendAsync(any(), any());
        }
    }

    @Test
    void laterSpeechStillInterruptsPlaybackAtOnset() throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            when(fixture.output.interruptIfCurrent(1, "caller speech")).thenAnswer(invocation -> {
                call.interrupt(2);
                return 2L;
            });
            fixture.finalResult(0, 0, 300, "第一句");
            drainCallbacks(call);
            fixture.begin(1, 900);
            fixture.begin(1, 900);
            drainCallbacks(call);
            verify(fixture.output).interruptIfCurrent(1, "caller speech");
            verify(fixture.output, never()).transcript(2, "第二句");

            fixture.finalResult(1, 900, 1200, "第二句");
            drainCallbacks(call);
            verify(fixture.output).transcript(1, "第一句");
            verify(fixture.output).transcript(2, "第二句");
            verify(fixture.output, times(1)).interruptIfCurrent(anyLong(), anyString());
        }
    }

    @Test
    void aDeferredFinalDoesNotSurviveAnInputCut() throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            fixture.takePacket();
            fixture.begin(1, 900);
            fixture.finalResult(0, 0, 100, "切断前");
            drainCallbacks(call);
            call.interrupt(2);
            fixture.finalResult(1, 900, 940, "");
            fixture.finalResult(2, 1200, 1400, "切断后");
            drainCallbacks(call);

            verify(fixture.output, never()).transcript(anyLong(), eq("切断前"));
            verify(fixture.output).transcript(2, "切断后");
        }
    }

    @Test
    void reconnectClearsTheDeferredFinalAndRestartsSentenceIndices() throws Exception {
        try (var fixture = new Fixture()) {
            var call = fixture.start();
            fixture.begin(1, 900);
            fixture.finalResult(0, 0, 300, "旧连接");
            drainCallbacks(call);
            String previous = fixture.voiceId;
            fixture.listener.onClose(fixture.socket, 1001, "test reconnect");
            await().atMost(Duration.ofSeconds(4)).until(
                    () -> !previous.equals(fixture.voiceId) && call.status().equals(SpeechStatus.READY));
            fixture.finalResult(0, 0, 300, "新连接");
            drainCallbacks(call);

            verify(fixture.output, never()).transcript(anyLong(), eq("旧连接"));
            verify(fixture.output).transcript(1, "新连接");
        }
    }

    private static void drainCallbacks(StreamingSpeechCall call) throws Exception {
        var drained = new CompletableFuture<Void>();
        assertTrue(call.dispatch(() -> drained.complete(null)));
        drained.get(2, TimeUnit.SECONDS);
    }

    private static CountDownLatch pauseLoop(StreamingSpeechCall call) throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        assertTrue(call.dispatch(() -> {
            entered.countDown();
            waitForRelease(release);
        }));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        return release;
    }

    private static void waitForRelease(CountDownLatch release) {
        try {
            release.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static PcmPacket frame(int marker) {
        var pcm = new byte[320];
        Arrays.fill(pcm, (byte) marker);
        return new PcmPacket(pcm, 8000, System.nanoTime());
    }

    private static byte[] asrPacket(int... markers) {
        var pcm = new byte[3200];
        for (int offset = 0; offset < markers.length; offset++) {
            Arrays.fill(pcm, offset * 320, (offset + 1) * 320, (byte) markers[offset]);
        }
        return pcm;
    }

    private static final class Fixture implements AutoCloseable {
        private static final Pattern VOICE_ID = Pattern.compile("(?:^|&)voice_id=([0-9a-f-]+)(?:&|$)");
        private final ObjectMapper json = new ObjectMapper();
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private final HttpClient http = mock(HttpClient.class);
        private final WebSocket socket = mock(WebSocket.class);
        private final SpeechBackend.Output output = mock(SpeechBackend.Output.class);
        private final LinkedBlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        private final AtomicInteger packetCount = new AtomicInteger();
        private final AtomicReference<Runnable> duringNextWrite = new AtomicReference<>();
        private final StreamingSpeech service;
        private volatile WebSocket.Listener listener;
        private volatile String voiceId;

        Fixture() {
            var builder = mock(WebSocket.Builder.class);
            when(http.newWebSocketBuilder()).thenReturn(builder);
            when(builder.connectTimeout(any())).thenReturn(builder);
            when(builder.buildAsync(any(), any())).thenAnswer(invocation -> {
                URI uri = invocation.getArgument(0);
                var match = VOICE_ID.matcher(uri.getRawQuery());
                assertTrue(match.find());
                voiceId = match.group(1);
                listener = invocation.getArgument(1);
                listener.onOpen(socket);
                onAsrText(json.createObjectNode().put("code", 0).put("voice_id", voiceId).toString());
                return CompletableFuture.completedFuture(socket);
            });
            when(socket.sendBinary(any(), eq(true))).thenAnswer(invocation -> {
                ByteBuffer payload = invocation.getArgument(0);
                byte[] bytes = new byte[payload.remaining()];
                payload.get(bytes);
                packetCount.incrementAndGet();
                packets.add(bytes);
                Runnable pause = duringNextWrite.getAndSet(null);
                if (pause != null) {
                    pause.run();
                }
                return CompletableFuture.completedFuture(socket);
            });
            when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
                onAsrText(json.createObjectNode().put("code", 0).put("voice_id", voiceId).put("final", 1).toString());
                return CompletableFuture.completedFuture(socket);
            });
            when(http.sendAsync(any(), any())).thenReturn(new CompletableFuture<>());

            var asr = URI.create("ws://127.0.0.1:1/asr");
            var tts = URI.create("ws://127.0.0.1:1/tts");
            var web = URI.create("http://127.0.0.1:1");
            var settings = new StreamingSpeechSettings(asr, "12345", "asr-id", "asr-key", tts, web,
                    "tts-app", "tts-id", "tts-key", "voice", web, null);
            service = new StreamingSpeech(settings, http, json, meters, false);
        }

        StreamingSpeechCall start() {
            var call = (StreamingSpeechCall) service.open("review", output);
            await().atMost(Duration.ofSeconds(4)).until(() -> call.status().equals(SpeechStatus.READY));
            return call;
        }

        byte[] takePacket() throws InterruptedException {
            var packet = packets.poll(2, TimeUnit.SECONDS);
            assertNotNull(packet);
            return packet;
        }

        void finalResult(int index, long start, long end, String text) {
            result(2, index, start, end, text);
        }

        void begin(int index, long start) {
            result(0, index, start, start, "");
        }

        private void result(int slice, int index, long start, long end, String text) {
            var event = json.createObjectNode().put("code", 0).put("voice_id", voiceId);
            event.putObject("result").put("slice_type", slice).put("index", index).put("start_time", start)
                    .put("end_time", end).put("voice_text_str", text);
            onAsrText(event.toString());
        }

        private void onAsrText(String text) {
            listener.onText(socket, text, true);
        }

        @Override
        public void close() {
            service.close();
            meters.close();
        }
    }
}
