package com.remond.speechgateway.provider.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RealtimeSpeechCallTest {
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void stopDeadlines() {
        deadlines.shutdownNow();
    }

    @Test
    void stalledSendMakesReadySessionUnavailableAndAbortsSocket() {
        var transport = transport();
        WebSocket socket = transport.socket();
        var stalled = new CompletableFuture<WebSocket>();
        when(socket.sendText(anyString(), eq(true)))
                .thenReturn(CompletableFuture.completedFuture(socket)).thenReturn(stalled);
        try (var call = openCall(transport, new ObjectMapper(), mock(SpeechBackend.Output.class))) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            assertThat(call.status()).isEqualTo(SpeechStatus.READY);
            call.accept(1, new PcmPacket(new byte[320], 8_000, 0));
            create(call, socket, "reply");
            call.interrupt(2);

            await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
                assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_send_timeout"));
                verify(socket).abort();
            });
            stalled.complete(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_send_timeout"));
            verify(socket, times(2)).sendText(anyString(), eq(true));
        }
    }

    @Test
    void audioBackpressureCannotEvictAPendingModelCancel() throws Exception {
        var transport = transport();
        WebSocket socket = transport.socket();
        ObjectMapper json = new ObjectMapper();
        List<String> sent = new ArrayList<>();
        CompletableFuture<WebSocket> blocked = new CompletableFuture<>();
        when(socket.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return sent.size() == 2 ? blocked : CompletableFuture.completedFuture(socket);
        });

        try (var call = openCall(transport, json, mock(SpeechBackend.Output.class))) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            PcmPacket frame = new PcmPacket(new byte[320], 8000, 0);
            call.accept(1, frame);
            create(call, socket, "old-reply");
            addAudioPart(call, socket, "old-reply", "old-item", 0);
            call.interrupt(2);
            for (int i = 0; i < 100; i++) {
                call.accept(2, frame);
            }
            assertThat(sent).hasSize(2);

            blocked.complete(socket);

            assertThat(sent).hasSize(77);
            var cancel = json.readTree(sent.get(2));
            assertThat(cancel.path("type").asText()).isEqualTo("response.cancel");
            assertThat(cancel.path("response_id").asText()).isEqualTo("old-reply");
            var truncate = json.readTree(sent.get(3));
            assertThat(truncate.path("type").asText()).isEqualTo("conversation.item.truncate");
            assertThat(truncate.path("item_id").asText()).isEqualTo("old-item");
            assertThat(truncate.path("audio_end_ms").asInt(-1)).isZero();
            assertThat(json.readTree(sent.get(4)).path("type").asText()).isEqualTo("input_audio_buffer.append");
        }
    }

    @Test
    void aCompletedResponseTruncatesAtTheContiguousRtpPrefixWithoutCancelling() throws Exception {
        var transport = transport();
        WebSocket socket = transport.socket();
        ObjectMapper json = new ObjectMapper();
        var output = acceptingOutput();
        try (var call = openCall(transport, json, output)) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "complete");
            trackedDelta(call, socket, "complete", "item", 0, new byte[960 * 3]);
            done(call, socket, "complete", "completed");
            var receipts = ArgumentCaptor.forClass(Runnable.class);
            verify(output, times(3)).offerModelAudio(eq(1L), any(byte[].class), eq(24_000), receipts.capture());
            receipts.getAllValues().get(0).run();
            receipts.getAllValues().get(2).run(); // The middle frame was evicted before RTP send.

            call.interrupt(2);
            var sent = ArgumentCaptor.forClass(String.class);
            verify(socket, times(2)).sendText(sent.capture(), eq(true));
            var truncate = json.readTree(sent.getAllValues().get(1));
            assertThat(truncate.path("type").asText()).isEqualTo("conversation.item.truncate");
            assertThat(truncate.path("item_id").asText()).isEqualTo("item");
            assertThat(truncate.path("content_index").asInt(-1)).isZero();
            assertThat(truncate.path("audio_end_ms").asLong()).isEqualTo(20);
        }
    }

    @Test
    void audioOutsideContentIndexZeroStillPlaysWithoutSendingAnInvalidTruncate() {
        var transport = transport();
        WebSocket socket = transport.socket();
        var output = acceptingOutput();
        try (var call = openCall(transport, new ObjectMapper(), output)) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "reply");
            addAudioPart(call, socket, "reply", "other-part", 2);
            trackedDelta(call, socket, "reply", "other-part", 2, new byte[960]);
            done(call, socket, "reply", "completed");

            call.interrupt(2);

            verify(output).offerModelAudio(1, new byte[960], 24_000, null);
            verify(socket).sendText(anyString(), eq(true)); // Only session.update.
        }
    }

    @Test
    void interruptionBeforeTheFirstAudioPartTruncatesItWhenItsIdArrives() throws Exception {
        var transport = transport();
        WebSocket socket = transport.socket();
        ObjectMapper json = new ObjectMapper();
        var output = acceptingOutput();
        try (var call = openCall(transport, json, output)) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "cancelled");

            call.interrupt(2);
            addAudioPart(call, socket, "cancelled", "late-item", 0);
            trackedDelta(call, socket, "cancelled", "late-item", 0, new byte[960]);
            done(call, socket, "cancelled", "cancelled");

            var sent = ArgumentCaptor.forClass(String.class);
            verify(socket, times(3)).sendText(sent.capture(), eq(true));
            assertThat(json.readTree(sent.getAllValues().get(1)).path("type").asText()).isEqualTo("response.cancel");
            var truncate = json.readTree(sent.getAllValues().get(2));
            assertThat(truncate.path("type").asText()).isEqualTo("conversation.item.truncate");
            assertThat(truncate.path("item_id").asText()).isEqualTo("late-item");
            assertThat(truncate.path("audio_end_ms").asInt(-1)).isZero();
            verifyNoInteractions(output);
        }
    }

    @Test
    void playbackOverflowCancelsOnlyOnceAndKeepsTheSentPrefixForTheNextTurn() throws Exception {
        var transport = transport();
        WebSocket socket = transport.socket();
        ObjectMapper json = new ObjectMapper();
        var output = mock(SpeechBackend.Output.class);
        when(output.offerModelAudio(anyLong(), any(byte[].class), anyInt(), nullable(Runnable.class)))
                .thenReturn(true, false, true);
        try (var call = openCall(transport, json, output)) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "long");
            trackedDelta(call, socket, "long", "long-item", 0, new byte[960 * 3]);
            trackedDelta(call, socket, "long", "long-item", 0, new byte[960]);
            done(call, socket, "long", "completed");
            assertThat(call.status()).isEqualTo(SpeechStatus.degraded("realtime_playback_overflow"));

            var receipts = ArgumentCaptor.forClass(Runnable.class);
            verify(output, times(2)).offerModelAudio(eq(1L), any(byte[].class), eq(24_000), receipts.capture());
            receipts.getAllValues().get(0).run();
            call.interrupt(2);
            var sent = ArgumentCaptor.forClass(String.class);
            verify(socket, times(3)).sendText(sent.capture(), eq(true));
            var cancel = json.readTree(sent.getAllValues().get(1));
            assertThat(cancel.path("type").asText()).isEqualTo("response.cancel");
            assertThat(cancel.path("response_id").asText()).isEqualTo("long");
            var truncate = json.readTree(sent.getAllValues().get(2));
            assertThat(truncate.path("type").asText()).isEqualTo("conversation.item.truncate");
            assertThat(truncate.path("item_id").asText()).isEqualTo("long-item");
            assertThat(truncate.path("audio_end_ms").asInt()).isEqualTo(20);

            create(call, socket, "fresh");
            trackedDelta(call, socket, "fresh", "fresh-item", 0, new byte[960]);
            done(call, socket, "fresh", "completed");
            assertThat(call.status()).isEqualTo(SpeechStatus.READY);
            verify(output).offerModelAudio(eq(2L), any(byte[].class), eq(24_000), any(Runnable.class));
        }
    }

    @Test
    void anOverflowAtAnAlreadyCompletedTailDoesNotCancelTheModel() throws Exception {
        var transport = transport();
        WebSocket socket = transport.socket();
        ObjectMapper json = new ObjectMapper();
        try (var call = openCall(transport, json, mock(SpeechBackend.Output.class))) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "complete");
            trackedDelta(call, socket, "complete", "tail", 0, new byte[100]);
            done(call, socket, "complete", "completed");
            assertThat(call.status()).isEqualTo(SpeechStatus.degraded("realtime_playback_overflow"));

            call.interrupt(2);
            var sent = ArgumentCaptor.forClass(String.class);
            verify(socket, times(2)).sendText(sent.capture(), eq(true));
            var truncate = json.readTree(sent.getAllValues().get(1));
            assertThat(truncate.path("type").asText()).isEqualTo("conversation.item.truncate");
            assertThat(truncate.path("item_id").asText()).isEqualTo("tail");
            assertThat(truncate.path("audio_end_ms").asInt(-1)).isZero();
        }
    }

    @Test
    void aFullyTransmittedShortTailDoesNotNeedTruncation() {
        var transport = transport();
        WebSocket socket = transport.socket();
        var output = acceptingOutput();
        try (var call = openCall(transport, new ObjectMapper(), output)) {
            call.onOpen(socket);
            call.onText(socket, "{\"type\":\"session.updated\"}", true);
            create(call, socket, "short");
            trackedDelta(call, socket, "short", "short-item", 0, new byte[100]);
            done(call, socket, "short", "completed");
            var receipt = ArgumentCaptor.forClass(Runnable.class);
            verify(output).offerModelAudio(eq(1L), eq(new byte[960]), eq(24_000), receipt.capture());
            receipt.getValue().run();

            call.interrupt(2);
            verify(socket, times(1)).sendText(anyString(), eq(true)); // Only session.update.
        }
    }

    @Test
    void responsePcmIsFramedAcrossDeltasAndOnlyItsCompletedTailIsPadded() {
        var transport = transport();
        var output = acceptingOutput();
        byte[] pcm = new byte[965];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (byte) i;
        }
        try (var call = openCall(transport, new ObjectMapper(), output)) {
            create(call, transport.socket(), "reply");
            delta(call, transport.socket(), "reply", Arrays.copyOf(pcm, 501));
            verifyNoInteractions(output);
            delta(call, transport.socket(), "reply", Arrays.copyOfRange(pcm, 501, pcm.length));
            done(call, transport.socket(), "reply", "completed");

            var playback = inOrder(output);
            playback.verify(output).offerModelAudio(1, Arrays.copyOf(pcm, 960), 24_000, null);
            playback.verify(output).offerModelAudio(1, Arrays.copyOf(Arrays.copyOfRange(pcm, 960, 964), 960), 24_000, null);
            playback.verifyNoMoreInteractions();
        }
    }

    @Test
    void failedAndInterruptedResponsesDoNotFlushLatePcmIntoTheNextReply() {
        var transport = transport();
        var output = acceptingOutput();
        try (var call = openCall(transport, new ObjectMapper(), output)) {
            create(call, transport.socket(), "failed");
            delta(call, transport.socket(), "failed", new byte[] {1, 2});
            done(call, transport.socket(), "failed", "failed");
            create(call, transport.socket(), "old");
            delta(call, transport.socket(), "old", new byte[] {3, 4});
            call.interrupt(2);
            delta(call, transport.socket(), "old", new byte[960]);
            done(call, transport.socket(), "old", "completed");
            verifyNoInteractions(output);

            create(call, transport.socket(), "fresh");
            byte[] sample = {9, 10};
            delta(call, transport.socket(), "fresh", sample);
            done(call, transport.socket(), "fresh", "completed");
            var playback = inOrder(output);
            playback.verify(output).offerModelAudio(2, Arrays.copyOf(sample, 960), 24_000, null);
            playback.verifyNoMoreInteractions();
        }
    }

    @Test
    void readinessWaitsForSessionAcknowledgementAndDropsOnDisconnect() {
        var transport = transport();
        try (var call = openCall(transport, new ObjectMapper(), mock(SpeechBackend.Output.class))) {
            assertThat(call.status()).isEqualTo(SpeechStatus.CONNECTING);
            call.onOpen(transport.socket());
            assertThat(call.status()).isEqualTo(SpeechStatus.CONNECTING);
            call.onText(transport.socket(), "{\"type\":\"session.updated\"}", true);
            assertThat(call.status()).isEqualTo(SpeechStatus.READY);
            call.onClose(transport.socket(), 1011, "provider disconnected");
            assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_connection_closed"));
        }
    }

    @Test
    void missingSessionAcknowledgementTimesOutAndLateEventsCannotReviveIt() {
        var transport = transport();
        try (var call = openCall(transport, new ObjectMapper(), mock(SpeechBackend.Output.class),
                Duration.ofMillis(100))) {
            call.onOpen(transport.socket());
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_setup_timeout")));
            call.onText(transport.socket(), "{\"type\":\"session.updated\"}", true);
            assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_setup_timeout"));
        }
    }

    @Test
    void sessionConfigurationErrorFailsBeforeReadiness() {
        var transport = transport();
        try (var call = openCall(transport, new ObjectMapper(), mock(SpeechBackend.Output.class))) {
            call.onOpen(transport.socket());
            call.onText(transport.socket(), "{\"type\":\"error\"}", true);
            assertThat(call.status()).isEqualTo(SpeechStatus.unavailable("model_configuration_rejected"));
        }
    }

    private static SpeechBackend.Output acceptingOutput() {
        var output = mock(SpeechBackend.Output.class);
        when(output.offerModelAudio(anyLong(), any(byte[].class), anyInt(), nullable(Runnable.class))).thenReturn(true);
        return output;
    }

    private static void create(RealtimeSpeechCall call, WebSocket socket, String id) {
        call.onText(socket, "{\"type\":\"response.created\",\"response\":{\"id\":\"%s\"}}".formatted(id), true);
    }

    private static void delta(RealtimeSpeechCall call, WebSocket socket, String id, byte[] pcm) {
        call.onText(socket, "{\"type\":\"response.output_audio.delta\",\"response_id\":\"%s\",\"delta\":\"%s\"}"
                .formatted(id, Base64.getEncoder().encodeToString(pcm)), true);
    }

    private static void trackedDelta(RealtimeSpeechCall call, WebSocket socket, String id, String itemId,
            int index, byte[] pcm) {
        call.onText(socket, ("{\"type\":\"response.output_audio.delta\",\"response_id\":\"%s\","
                + "\"item_id\":\"%s\",\"content_index\":%d,\"delta\":\"%s\"}")
                .formatted(id, itemId, index, Base64.getEncoder().encodeToString(pcm)), true);
    }

    private static void addAudioPart(RealtimeSpeechCall call, WebSocket socket, String id, String itemId, int index) {
        call.onText(socket, ("{\"type\":\"response.content_part.added\",\"response_id\":\"%s\",\"item_id\":\"%s\","
                + "\"content_index\":%d,\"part\":{\"type\":\"audio\"}}").formatted(id, itemId, index), true);
    }

    private static void done(RealtimeSpeechCall call, WebSocket socket, String id, String status) {
        call.onText(socket, "{\"type\":\"response.done\",\"response\":{\"id\":\"%s\",\"status\":\"%s\"}}"
                .formatted(id, status), true);
    }

    private static Transport transport() {
        HttpClient http = mock(HttpClient.class);
        WebSocket.Builder builder = mock(WebSocket.Builder.class);
        WebSocket socket = mock(WebSocket.class);
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any(Duration.class))).thenReturn(builder);
        when(builder.buildAsync(any(URI.class), any(WebSocket.Listener.class)))
                .thenReturn(CompletableFuture.completedFuture(socket));
        when(socket.sendText(anyString(), eq(true))).thenReturn(CompletableFuture.completedFuture(socket));
        return new Transport(http, socket);
    }

    private RealtimeSpeechCall openCall(Transport transport, ObjectMapper json, SpeechBackend.Output output) {
        return openCall(transport, json, output, Duration.ofSeconds(8));
    }

    private RealtimeSpeechCall openCall(Transport transport, ObjectMapper json, SpeechBackend.Output output,
            Duration setupTimeout) {
        SpeechSettings settings = new SpeechSettings(SpeechSettings.Mode.REALTIME, null,
                URI.create("ws://127.0.0.1/realtime"), null, null, null, "test", "test", null, "");
        return new RealtimeSpeechCall(settings, transport.http(), json, output, deadlines, setupTimeout);
    }

    private record Transport(HttpClient http, WebSocket socket) {}
}
