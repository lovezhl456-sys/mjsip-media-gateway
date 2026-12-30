package com.remond.speechgateway.provider.openai;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import com.remond.voice.trace.VoiceTrace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class LiveSpeechCallTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retriesOnlyOnePreSessionTimeoutAndRejectsRetiredCallbacks(boolean retrySucceeds) throws Exception {
        var http = mock(HttpClient.class);
        var builder = mock(WebSocket.Builder.class);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var futures = new LinkedBlockingQueue<CompletableFuture<WebSocket>>();
        var budgets = new LinkedBlockingQueue<Duration>();
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenAnswer(invocation -> {
            budgets.add(invocation.getArgument(0));
            return builder;
        });
        when(builder.buildAsync(any(), any())).thenAnswer(invocation -> {
            listeners.add(invocation.getArgument(1));
            var future = new CompletableFuture<WebSocket>();
            futures.add(future);
            return future;
        });
        var settings = new LiveSettings(URI.create("ws://127.0.0.1:1/v1/live/sessions"), null, null);
        var control = new ScheduledThreadPoolExecutor(1);
        var output = mock(SpeechBackend.TracedOutput.class);
        var timing = mock(VoiceTrace.Call.class);
        when(output.timing()).thenReturn(timing);
        when(timing.enabled()).thenReturn(true);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = new LiveSpeechCall(settings, http, JSON, output,
                        control, clock.assign(), Duration.ofSeconds(3), "handshake", null, null, null)) {
            var retired = takeListener(listeners);
            futures.remove().completeExceptionally(new HttpTimeoutException("first handshake"));
            var retry = takeListener(listeners);
            assertTrue(budgets.remove().compareTo(budgets.remove()) > 0);
            var late = mock(WebSocket.class);
            retired.onOpen(late);
            retired.onError(late, new IllegalStateException("late failure"));
            verify(late).abort();
            if (retrySucceeds) {
                var socket = inputMarkers(new LinkedBlockingQueue<>());
                retry.onOpen(socket);
                futures.remove().complete(socket);
                ready(retry, socket);
                assertEquals(SpeechStatus.READY, call.status());
            } else {
                futures.remove().completeExceptionally(new HttpTimeoutException("second handshake"));
                assertEquals(SpeechStatus.unavailable("live_connection_failed"), call.status());
            }
            verify(builder, times(2)).buildAsync(any(), any());
            var starts = ArgumentCaptor.forClass(Long.class);
            var outcomes = ArgumentCaptor.forClass(Boolean.class);
            verify(timing, times(2)).elapsed(eq("live.ws_open"), anyLong(), starts.capture(), outcomes.capture());
            assertEquals(List.of(false, retrySucceeds), outcomes.getAllValues());
            var setupStart = ArgumentCaptor.forClass(Long.class);
            verify(timing).measure(eq("live.ready"), anyLong(), setupStart.capture(), anyLong(), eq(retrySucceeds));
            assertTrue(setupStart.getValue() <= starts.getAllValues().get(0));
            assertTrue(starts.getAllValues().get(0) < starts.getAllValues().get(1));
            verify(timing, times(retrySucceeds ? 1 : 0)).measure(
                    eq("live.await_started"), anyLong(), anyLong(), anyLong(), eq(true));
            verify(timing, times(0)).measure(eq("live.await_started"), anyLong(), anyLong(), anyLong(), eq(false));
        } finally {
            control.shutdownNow();
        }
    }

    @Test
    void telephoneCaptureTimeIncludesTheWaitBeforeTheLiveCallback() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var meters = new SimpleMeterRegistry();
        var received = new LinkedBlockingQueue<Integer>();
        try (var clock = new LiveAudioClock(meters, "test");
                var call = openCall(inputMarkers(received), control, clock.assign())) {
            long expired = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(300);
            call.accept(1, frame(128, 960, expired));
            call.accept(1, frame(512));
            assertEquals(512, received.poll(2, TimeUnit.SECONDS));
            assertEquals(1.0, meters.get("speech.gateway.live.audio.input.dropped").tag("shard", "0").counter().count());
        } finally {
            control.shutdownNow();
        }
    }

    @Test
    void expiredPartialFrameDoesNotMixWithNewInput() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var received = new LinkedBlockingQueue<Integer>();
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = openCall(inputMarkers(received), control, clock.assign())) {
            long captured = System.nanoTime();
            call.accept(1, frame(128, 480, captured));
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(2))
                    .until(() -> System.nanoTime() - captured >= TimeUnit.MILLISECONDS.toNanos(120));
            long now = System.nanoTime();
            call.accept(1, frame(512, 480, now));
            call.accept(1, frame(512, 480, now));
            assertEquals(512, received.poll(2, TimeUnit.SECONDS));
        } finally {
            control.shutdownNow();
        }
    }

    @Test
    void externalCutDiscardsQueuedAndPartialTelephoneAudio() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var received = new LinkedBlockingQueue<Integer>();
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = openCall(inputMarkers(received), control, clock.assign())) {
            synchronized (call) {
                long old = System.nanoTime() - 1;
                call.accept(1, frame(128, 960, old));
                call.accept(1, frame(256, 480, old));
                call.discardTelephoneInputBefore(System.nanoTime());
                call.interrupt(2);
                call.accept(2, frame(512));
            }
            assertEquals(512, received.poll(2, TimeUnit.SECONDS));
            call.accept(2, frame(1024));
            assertEquals(1024, received.poll(2, TimeUnit.SECONDS));
        } finally {
            control.shutdownNow();
        }
    }

    @Test
    void externalCutSeparatesSocketOutputAndPreservesPostCutInputWhileReplacementStarts() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var played = new LinkedBlockingQueue<String>();
        var output = mock(SpeechBackend.Output.class, invocation -> {
            if ("play".equals(invocation.getMethod().getName())) {
                long generation = invocation.getArgument(0);
                byte[] pcm = invocation.getArgument(1);
                played.add(generation + "/" + ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort());
            }
            return org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation);
        });
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var freshInput = new LinkedBlockingQueue<Integer>();
        var newSocket = inputMarkers(freshInput);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners, output, Duration.ofSeconds(3))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);
            delta(old, oldSocket, 11, 960);
            assertEquals("1/11", played.poll());
            delta(old, oldSocket, 12, 480);

            long beforeCut = System.nanoTime();
            assertEquals(2, externalCut(call, 2));
            var fresh = takeListener(listeners);
            fresh.onOpen(newSocket);
            assertEquals(SpeechStatus.degraded("live_reconnecting"), call.status());
            old.onOpen(oldSocket);
            old.onError(oldSocket, new IllegalStateException("old connection"));
            old.onClose(oldSocket, 1001, "previous socket");
            old.onText(oldSocket, "{\"type\":\"session.instructions.appended\",\"client_event_id\":\"client-update-2\"}", true);
            delta(old, oldSocket, 11, 960);
            assertTrue(played.isEmpty());

            call.accept(2, frame(64, 960, beforeCut));
            var expected = List.of(128, 129, 130, 131, 132, 133, 134, 135, 256, 512);
            for (int sample : expected.subList(0, 8)) {
                call.accept(2, frame(sample));
            }
            long duringSetup = System.nanoTime();
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(2))
                    .until(() -> System.nanoTime() - duringSetup >= TimeUnit.MILLISECONDS.toNanos(300));
            synchronized (call) {
                call.accept(2, frame(256, 960, duringSetup));
                call.accept(2, frame(512));
                ready(fresh, newSocket);
            }
            for (int sample : expected) {
                assertEquals(sample, freshInput.poll(2, TimeUnit.SECONDS));
            }
            assertTrue(freshInput.isEmpty());
            assertEquals(SpeechStatus.READY, call.status());
            delta(fresh, newSocket, 22, 480);
            assertTrue(played.isEmpty());
            delta(fresh, newSocket, 22, 480);
            assertEquals("2/22", played.poll());
            assertTrue(played.isEmpty());
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void preservesUsableSpeechPausesWhileTheReplacementSocketIsOpening() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var replacement = mock(WebSocket.class);
        var frames = new LinkedBlockingQueue<Integer>();
        when(replacement.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            var event = JSON.readTree(invocation.<String>getArgument(0));
            if ("session.input_audio.append".equals(event.path("type").asText())) {
                var pcm = ByteBuffer.wrap(Base64.getDecoder().decode(event.path("audio").asText()))
                        .order(ByteOrder.LITTLE_ENDIAN);
                for (int offset = 0; offset < pcm.limit(); offset += 960) {
                    frames.add((int) pcm.getShort(offset));
                }
            }
            return CompletableFuture.completedFuture(replacement);
        });
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners,
                        mock(SpeechBackend.Output.class), Duration.ofSeconds(3))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);
            call.interruptExternally(() -> {
                call.discardTelephoneInputBefore(System.nanoTime());
                return 2;
            });
            var next = takeListener(listeners);
            next.onOpen(replacement);
            // Media workers can deliver previously decoded frames together after a pause.
            long now = System.nanoTime();
            call.accept(2, new PcmPacket(frame(256).pcm16le(), 24000, now, 100));
            call.accept(2, new PcmPacket(frame(512).pcm16le(), 24000, now, 104));
            call.accept(2, new PcmPacket(frame(768).pcm16le(), 24000, now, 105));
            ready(next, replacement);
            for (int expected : new int[] {256, 0, 0, 0, 512, 768}) {
                assertEquals(expected, frames.poll(2, TimeUnit.SECONDS));
            }
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void reconnectBatchCatchesUpAfterADelayedSend() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var replacement = mock(WebSocket.class);
        var firstWrite = new CompletableFuture<WebSocket>();
        var batches = new LinkedBlockingQueue<Integer>();
        var audioEvents = new AtomicInteger();
        when(replacement.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            var event = JSON.readTree(invocation.<String>getArgument(0));
            if ("session.input_audio.append".equals(event.path("type").asText())) {
                int bytes = Base64.getDecoder().decode(event.path("audio").asText()).length;
                batches.add(bytes / 960);
                if (audioEvents.getAndIncrement() == 0) {
                    return firstWrite;
                }
            }
            return CompletableFuture.completedFuture(replacement);
        });
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners,
                        mock(SpeechBackend.Output.class), Duration.ofSeconds(3))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);
            assertEquals(2, externalCut(call, 2));
            var next = takeListener(listeners);
            next.onOpen(replacement);
            call.accept(2, frame(128, 8 * 960, System.nanoTime()));
            ready(next, replacement);
            assertEquals(2, batches.poll(2, TimeUnit.SECONDS));

            long started = System.nanoTime();
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(1))
                    .until(() -> System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(60));
            firstWrite.complete(replacement);

            assertEquals(4, batches.poll(2, TimeUnit.SECONDS));
            assertEquals(2, batches.poll(2, TimeUnit.SECONDS));
            assertEquals(1, batches.poll(2, TimeUnit.SECONDS));
        } finally {
            firstWrite.complete(replacement);
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void reconnectInputOverflowFailsWithoutReplayingTruncatedAudio() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var replacementInput = new LinkedBlockingQueue<Integer>();
        var replacement = inputMarkers(replacementInput);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners,
                        mock(SpeechBackend.Output.class), Duration.ofSeconds(10))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);
            assertEquals(2, externalCut(call, 2));
            var next = takeListener(listeners);
            next.onOpen(replacement);
            call.accept(2, frame(128, 501 * 960, System.nanoTime()));
            ready(next, replacement);
            verify(replacement).abort();
            assertEquals(SpeechStatus.unavailable("live_reconnect_input_overflow"), call.status());
            assertTrue(replacementInput.isEmpty());
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void supersededReconnectAndItsFailureCannotReviveOrCloseTheCurrentConnection() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var skippedSocket = inputMarkers(new LinkedBlockingQueue<>());
        var lastSocket = inputMarkers(new LinkedBlockingQueue<>());
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners,
                        mock(SpeechBackend.Output.class), Duration.ofSeconds(3))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);

            assertEquals(2, externalCut(call, 2));
            var skipped = takeListener(listeners);
            assertEquals(3, externalCut(call, 3));
            var last = takeListener(listeners);
            skipped.onOpen(skippedSocket);
            skipped.onError(skippedSocket, new IllegalStateException("superseded connection"));
            ready(skipped, skippedSocket);
            verify(skippedSocket).abort();
            assertEquals(SpeechStatus.degraded("live_reconnecting"), call.status());

            last.onOpen(lastSocket);
            ready(last, lastSocket);
            assertEquals(SpeechStatus.READY, call.status());
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void replacementThatNeverBecomesReadyExpiresAndCannotResumeOutput() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var oldSocket = inputMarkers(new LinkedBlockingQueue<>());
        var stalledSocket = inputMarkers(new LinkedBlockingQueue<>());
        var output = mock(SpeechBackend.Output.class);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners, output, Duration.ofSeconds(1))) {
            var old = takeListener(listeners);
            old.onOpen(oldSocket);
            ready(old, oldSocket);

            assertEquals(2, externalCut(call, 2));
            var stalled = takeListener(listeners);
            stalled.onOpen(stalledSocket);
            await().atMost(Duration.ofSeconds(3)).until(
                    () -> SpeechStatus.unavailable("live_setup_timeout").equals(call.status()));

            verify(stalledSocket, timeout(1000)).abort();
            ready(stalled, stalledSocket);
            delta(stalled, stalledSocket, 22, 960);
            delta(old, oldSocket, 11, 960);
            verify(output, times(0)).play(anyLong(), any(), anyInt());
            assertEquals(SpeechStatus.unavailable("live_setup_timeout"), call.status());
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void rejectedReconnectStillAbortsTheRetiredSocket() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var listeners = new LinkedBlockingQueue<WebSocket.Listener>();
        var socket = inputMarkers(new LinkedBlockingQueue<>());
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
                var call = reconnectable(control, workers, clock.assign(), listeners,
                        mock(SpeechBackend.Output.class), Duration.ofSeconds(3))) {
            var old = takeListener(listeners);
            old.onOpen(socket);
            ready(old, socket);

            control.shutdownNow();
            assertEquals(2, externalCut(call, 2));

            verify(socket).abort();
            assertEquals(SpeechStatus.unavailable("live_reconnect_unavailable"), call.status());
        } finally {
            control.shutdownNow();
            workers.shutdownNow();
        }
    }

    private static WebSocket.Listener takeListener(LinkedBlockingQueue<WebSocket.Listener> listeners) throws Exception {
        return java.util.Objects.requireNonNull(listeners.poll(2, TimeUnit.SECONDS), "expected a new Live WebSocket");
    }

    private static long externalCut(LiveSpeechCall call, long generation) {
        return call.interruptExternally(() -> {
            call.discardTelephoneInputBefore(System.nanoTime());
            call.interrupt(generation);
            return generation;
        });
    }

    private static void delta(WebSocket.Listener listener, WebSocket socket, int sample, int bytes) {
        String payload = Base64.getEncoder().encodeToString(frame(sample, bytes, System.nanoTime()).pcm16le());
        listener.onText(socket, JSON.createObjectNode().put("type", "session.output_audio.delta")
                .put("delta", payload).toString(), true);
    }

    private static LiveSpeechCall reconnectable(ScheduledThreadPoolExecutor control, ThreadPoolExecutor workers,
            LiveAudioClock.Lane lane, LinkedBlockingQueue<WebSocket.Listener> listeners, SpeechBackend.Output output,
            Duration setupBudget) {
        var http = mock(HttpClient.class);
        var builder = mock(WebSocket.Builder.class);
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(any(), any())).thenAnswer(invocation -> {
            listeners.add(invocation.getArgument(1));
            return new CompletableFuture<WebSocket>();
        });
        var settings = new LiveSettings(URI.create("ws://127.0.0.1:1/v1/live/sessions"), null, null);
        return new LiveSpeechCall(settings, http, JSON, output, control, lane, setupBudget, "reconnect",
                mock(LunaOrderAgent.class), mock(AlibabaPcmSpeech.class),
                new LiveClientDialogue.Workers(workers, workers, new java.util.concurrent.Semaphore(40)));
    }

    @Test
    void independentAudioClockSendsWhileControlIsBlockedAndClosesAfterSchedulerShutdown() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var audio = new CountDownLatch(3);
        var socket = mock(WebSocket.class);
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).contains("session.input_audio.append")) {
                audio.countDown();
            }
            return CompletableFuture.completedFuture(socket);
        });

        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test")) {
            control.execute(() -> {
                blocked.countDown();
                try {
                    release.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blocked.await(1, TimeUnit.SECONDS));

            try (var call = openCall(socket, control, clock.assign())) {
                assertTrue(audio.await(2, TimeUnit.SECONDS));
                control.shutdownNow();
            }
            verify(socket).abort();
        } finally {
            release.countDown();
            control.shutdownNow();
        }
    }

    @Test
    void resumedAudioClockDropsOnlyExpiredInputAndKeepsFreshFramesInOrder() throws Exception {
        var control = new ScheduledThreadPoolExecutor(1);
        var meters = new SimpleMeterRegistry();
        var socket = mock(WebSocket.class);
        var audioReceived = new CountDownLatch(4);
        var received = new ConcurrentLinkedQueue<Integer>();
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            var event = JSON.readTree(invocation.<String>getArgument(0));
            if ("session.input_audio.append".equals(event.path("type").asText())) {
                byte[] pcm = Base64.getDecoder().decode(event.path("audio").asText());
                int sample = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort();
                if (sample != 0) {
                    received.add(sample);
                    audioReceived.countDown();
                }
            }
            return CompletableFuture.completedFuture(socket);
        });

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var clock = new LiveAudioClock(meters, "test")) {
            var lane = clock.assign();
            lane.schedule(() -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }, 0);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try (var call = openCall(socket, control, lane)) {
                call.accept(1, frame(128));
                Thread.sleep(160);
                for (int sample : List.of(512, 1024, 2048, 4096)) {
                    call.accept(1, frame(sample));
                }
                release.countDown();
                assertTrue(audioReceived.await(2, TimeUnit.SECONDS), () -> "received " + received);
                assertEquals(List.of(512, 1024, 2048, 4096), List.copyOf(received));
                assertEquals(1.0, meters.get("speech.gateway.live.audio.input.dropped")
                        .tag("shard", "0").counter().count());
                assertTrue(meters.get("speech.gateway.live.audio.tick.missed")
                        .tag("shard", "0").counter().count() > 0);
            }
        } finally {
            release.countDown();
            control.shutdownNow();
        }
    }

    @Test
    void resumedWriteDropsExpiredAudioAndSendsClientCommandsBeforeFreshFrames() throws Exception {
        var socket = mock(WebSocket.class);
        var stalled = new CompletableFuture<WebSocket>();
        var firstAudio = new CountDownLatch(1);
        var freshAudio = new CountDownLatch(2);
        var received = new ConcurrentLinkedQueue<String>();
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            var event = JSON.readTree(invocation.<String>getArgument(0));
            if ("session.instructions.append".equals(event.path("type").asText())) {
                received.add(event.path("event_id").asText());
            } else if (event.has("audio")) {
                if (firstAudio.getCount() != 0) {
                    firstAudio.countDown();
                    return stalled;
                }
                int sample = ByteBuffer.wrap(Base64.getDecoder().decode(event.path("audio").asText()))
                        .order(ByteOrder.LITTLE_ENDIAN).getShort();
                if (sample != 0) {
                    received.add(Integer.toString(sample));
                    if (sample == 512 || sample == 1024) {
                        freshAudio.countDown();
                    }
                }
            }
            return CompletableFuture.completedFuture(socket);
        });
        var agent = mock(LunaOrderAgent.class);
        when(agent.reply(any())).thenReturn("测试。");
        var tts = mock(AlibabaPcmSpeech.class);
        when(tts.synthesize(anyString())).thenReturn(new byte[320]);
        var output = mock(SpeechBackend.Output.class);
        when(output.interruptIfCurrent(anyLong(), anyString())).thenReturn(2L);
        when(output.offerPlaybackCue(anyLong(), any(), anyInt(), any())).thenCallRealMethod();
        when(output.offerModelAudio(anyLong(), any(), anyInt(), any())).thenAnswer(invocation -> {
            Runnable receipt = invocation.getArgument(3);
            if (receipt != null) {
                receipt.run();
            }
            return true;
        });
        var control = new ScheduledThreadPoolExecutor(1);
        var workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
        var meters = new SimpleMeterRegistry();
        var listener = new AtomicReference<WebSocket.Listener>();
        try (var clock = new LiveAudioClock(meters, "test");
             var call = openCall(socket, control, clock.assign(), output, agent, tts, workers, listener)) {
            assertTrue(firstAudio.await(1, TimeUnit.SECONDS));
            call.accept(1, frame(128));
            listener.get().onText(socket, """
                    {"type":"session.input_transcript.delta","event_id":"t1","start_ms":100,"end_ms":400,"delta":"查订单"}
                    """, true);
            listener.get().onText(socket, """
                    {"type":"session.delegation.created","offset_ms":450,"delegation":{"target":"client","id":"d1"}}
                    """, true);
            await().atMost(Duration.ofSeconds(1)).until(() ->
                    call.liveProbeEvents().stream().anyMatch(event -> "completed".equals(event.kind())));
            assertEquals(SpeechStatus.READY, call.status());
            assertTrue(received.isEmpty());

            call.accept(1, frame(512));
            call.accept(1, frame(1024));
            assertTrue(stalled.complete(socket));
            assertTrue(freshAudio.await(1, TimeUnit.SECONDS));
            assertEquals(List.of("client-update-1", "client-update-2", "512", "1024"), List.copyOf(received));
            assertEquals(1.0, meters.get("speech.gateway.live.audio.input.dropped")
                    .tag("shard", "0").counter().count());
            assertTrue(meters.get("speech.gateway.live.audio.send.dropped")
                    .tag("shard", "0").counter().count() > 0);
        } finally {
            workers.shutdownNow();
            control.shutdownNow();
        }
    }

    @Test
    void stalledWriteTimesOutWithoutBlockingAnotherCallOnTheSameAudioLane() throws Exception {
        var socket = mock(WebSocket.class);
        var stalled = new CompletableFuture<WebSocket>();
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation ->
                invocation.<String>getArgument(0).contains("session.input_audio.append")
                        ? stalled : CompletableFuture.completedFuture(socket));
        var healthySocket = mock(WebSocket.class);
        var healthyAudio = new AtomicInteger();
        when(healthySocket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).contains("session.input_audio.append")) {
                healthyAudio.incrementAndGet();
            }
            return CompletableFuture.completedFuture(healthySocket);
        });
        var control = new ScheduledThreadPoolExecutor(1);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test")) {
            var lane = clock.assign();
            var output = mock(SpeechBackend.TracedOutput.class);
            var timing = mock(VoiceTrace.Call.class);
            when(output.timing()).thenReturn(timing);
            when(timing.enabled()).thenReturn(true);
            try (var call = openCall(socket, control, lane, output, null, null, null, new AtomicReference<>());
                 var healthy = openCall(healthySocket, control, lane)) {
                verify(socket, timeout(3500)).abort();
                assertEquals(SpeechStatus.unavailable("live_send_timeout"), call.status());
                var start = ArgumentCaptor.forClass(Long.class);
                verify(timing).elapsed(eq("live.ws_write_failed"), anyLong(), start.capture(), eq(false));
                assertTrue(System.nanoTime() - start.getValue() >= TimeUnit.SECONDS.toNanos(2));
                assertFalse(stalled.complete(socket));
                verify(socket, times(2)).sendText(anyString(), eq(true));
                assertEquals(SpeechStatus.READY, healthy.status());
                assertTrue(healthyAudio.get() >= 20);
            }
        } finally {
            control.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hangupSendsSessionCloseWhenCurrentWriteCompletes(boolean peerAcknowledgesFirst) throws Exception {
        var socket = mock(WebSocket.class);
        var stalled = new CompletableFuture<WebSocket>();
        var firstAudio = new CountDownLatch(1);
        var submitted = new ConcurrentLinkedQueue<String>();
        var closeWrite = new CompletableFuture<WebSocket>();
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            String type = JSON.readTree(invocation.<String>getArgument(0)).path("type").asText();
            submitted.add(type);
            if ("session.input_audio.append".equals(type)) {
                firstAudio.countDown();
                return stalled;
            }
            if ("session.close".equals(type)) {
                return closeWrite;
            }
            return CompletableFuture.completedFuture(socket);
        });
        when(socket.sendClose(eq(WebSocket.NORMAL_CLOSURE), eq("")))
                .thenReturn(CompletableFuture.completedFuture(socket));
        var listener = new AtomicReference<WebSocket.Listener>();
        var timing = mock(VoiceTrace.Call.class);
        var output = mock(SpeechBackend.TracedOutput.class);
        when(output.timing()).thenReturn(timing);
        when(timing.enabled()).thenReturn(true);
        var control = new ScheduledThreadPoolExecutor(1);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
             var call = openCall(socket, control, clock.assign(), output, null, null, null, listener)) {
            assertTrue(firstAudio.await(1, TimeUnit.SECONDS));
            call.accept(1, frame(128));
            call.close();
            assertEquals(List.of("session.start", "session.input_audio.append"), List.copyOf(submitted));
            verify(timing, times(0)).measure(eq("live.close_submit"), anyLong(), anyLong(), anyLong(), eq(true));
            assertTrue(stalled.complete(socket));
            assertEquals(List.of("session.start", "session.input_audio.append", "session.close"),
                    List.copyOf(submitted));
            var request = ArgumentCaptor.forClass(Long.class);
            var dispatch = ArgumentCaptor.forClass(Long.class);
            verify(timing).measure(eq("live.close_submit"), eq(1L), request.capture(), dispatch.capture(), eq(true));
            assertTrue(dispatch.getValue() >= request.getValue());
            if (!peerAcknowledgesFirst) {
                assertTrue(closeWrite.complete(socket));
            }
            listener.get().onText(socket, "{\"type\":\"session.closed\"}", true);
            if (peerAcknowledgesFirst) {
                assertTrue(closeWrite.complete(socket));
            }
            verify(timing).elapsed("live.close_write", 1L, dispatch.getValue(), true);
            verify(timing).elapsed("live.close_confirm", 1L, request.getValue(), true);
        } finally {
            control.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsWhetherTheCloseCommandReachedTheWriterBeforeItFailed(boolean failCloseCommand) throws Exception {
        var socket = mock(WebSocket.class);
        var audio = new CompletableFuture<WebSocket>();
        var firstAudio = new CountDownLatch(1);
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            String type = JSON.readTree(invocation.<String>getArgument(0)).path("type").asText();
            if ("session.input_audio.append".equals(type)) {
                firstAudio.countDown();
                return audio;
            }
            if ("session.close".equals(type)) {
                return CompletableFuture.failedFuture(new java.io.IOException("close write failed"));
            }
            return CompletableFuture.completedFuture(socket);
        });
        var timing = mock(VoiceTrace.Call.class);
        var output = mock(SpeechBackend.TracedOutput.class);
        when(output.timing()).thenReturn(timing);
        when(timing.enabled()).thenReturn(true);
        var control = new ScheduledThreadPoolExecutor(1);
        try (var clock = new LiveAudioClock(new SimpleMeterRegistry(), "test");
             var call = openCall(socket, control, clock.assign(), output, null, null, null, new AtomicReference<>())) {
            assertTrue(firstAudio.await(1, TimeUnit.SECONDS));
            call.close();
            if (failCloseCommand) {
                assertTrue(audio.complete(socket));
            } else {
                assertTrue(audio.completeExceptionally(new java.io.IOException("previous write failed")));
            }
            verify(socket).abort();
            verify(timing, times(failCloseCommand ? 1 : 0)).measure(
                    eq("live.close_submit"), eq(1L), anyLong(), anyLong(), eq(true));
            verify(timing, times(failCloseCommand ? 1 : 0)).elapsed(
                    eq("live.close_write"), eq(1L), anyLong(), eq(false));
            verify(timing).elapsed(eq("live.close_confirm"), eq(1L), anyLong(), eq(false));
            assertEquals(SpeechStatus.unavailable("live_send_failed"), call.status());
        } finally {
            control.shutdownNow();
        }
    }

    private static LiveSpeechCall openCall(WebSocket socket, ScheduledThreadPoolExecutor control,
            LiveAudioClock.Lane lane) {
        return openCall(socket, control, lane, mock(SpeechBackend.Output.class), null, null, null,
                new AtomicReference<>());
    }

    private static LiveSpeechCall openCall(WebSocket socket, ScheduledThreadPoolExecutor control,
            LiveAudioClock.Lane lane, SpeechBackend.Output output, LunaOrderAgent agent, AlibabaPcmSpeech tts,
            ThreadPoolExecutor workers, AtomicReference<WebSocket.Listener> listener) {
        var http = mock(HttpClient.class);
        var builder = mock(WebSocket.Builder.class);
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(any(), any())).thenAnswer(invocation -> {
            listener.set(invocation.getArgument(1));
            return CompletableFuture.completedFuture(socket);
        });

        var settings = new LiveSettings(URI.create("ws://127.0.0.1:1/v1/live/sessions"), null, null);
        var call = new LiveSpeechCall(settings, http, JSON, output,
                control, lane, Duration.ofSeconds(10), "probe-00000000000000000000000000000000", agent, tts,
                workers == null ? null : new LiveClientDialogue.Workers(workers, workers,
                        new java.util.concurrent.Semaphore(40)));
        listener.get().onOpen(socket);
        ready(listener.get(), socket);
        return call;
    }

    private static void ready(WebSocket.Listener listener, WebSocket socket) {
        listener.onText(socket, """
                {"type":"session.started","session":{"id":"fixture","model":"gpt-live-1"}}
                """, true);
    }

    private static PcmPacket frame(int sample) {
        return frame(sample, 960, System.nanoTime());
    }

    private static PcmPacket frame(int sample, int bytes, long capturedAt) {
        var pcm = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        while (pcm.hasRemaining()) {
            pcm.putShort((short) sample);
        }
        return new PcmPacket(pcm.array(), 24_000, capturedAt);
    }

    private static WebSocket inputMarkers(LinkedBlockingQueue<Integer> received) {
        var socket = mock(WebSocket.class);
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            var event = JSON.readTree(invocation.<String>getArgument(0));
            if ("session.input_audio.append".equals(event.path("type").asText())) {
                var pcm = ByteBuffer.wrap(Base64.getDecoder().decode(event.path("audio").asText()))
                        .order(ByteOrder.LITTLE_ENDIAN);
                for (int offset = 0; offset < pcm.limit(); offset += 960) {
                    int first = pcm.getShort(offset);
                    if (first != 0) {
                        received.add(first);
                    }
                }
            }
            return CompletableFuture.completedFuture(socket);
        });
        return socket;
    }
}
