package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.provider.SpeechBackend;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class RealtimeSpeechCall implements SpeechBackend.MeasuredInput, WebSocket.Listener {
    private static final Logger LOG = LoggerFactory.getLogger(RealtimeSpeechCall.class);
    private static final int RATE = RealtimePlayback.SAMPLE_RATE;
    private static final int MAX_QUEUED_EVENTS = 75;
    private static final int MAX_EVENT_CHARS = 512 * 1024;
    private static final int SEND_TIMEOUT_SECONDS = 2;

    private final ObjectMapper json;
    private final Output output;
    private final long connectingAt = System.nanoTime();
    private final Map<String, Long> firstAudioPending = new java.util.concurrent.ConcurrentHashMap<>();
    private final String initialSessionEvent;
    private final RealtimePlayback playback = new RealtimePlayback();
    private final Object sendLock = new Object();
    private final ArrayDeque<String> pendingAudio = new ArrayDeque<>();
    private final ArrayDeque<String> pendingControls = new ArrayDeque<>();
    private final StringBuilder incoming = new StringBuilder();
    private WebSocket socket;
    private CompletableFuture<WebSocket> handshake;
    private ScheduledFuture<?> startupDeadline;
    private boolean sending;
    private boolean configured;
    private volatile boolean closed;
    private volatile SpeechStatus status = SpeechStatus.CONNECTING;

    RealtimeSpeechCall(SpeechSettings settings, HttpClient http, ObjectMapper json, Output output,
            ScheduledExecutorService deadlines, Duration setupTimeout) {
        this.json = json;
        this.output = output;
        initialSessionEvent = sessionUpdate(settings);

        String endpoint = settings.realtimeUrl().toString();
        URI uri = URI.create(endpoint + (endpoint.contains("?") ? "&" : "?")
                + "model=" + URLEncoder.encode(settings.realtimeModel(), StandardCharsets.UTF_8));
        WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8));
        if (settings.apiKey() != null && !settings.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + settings.apiKey());
        }
        synchronized (sendLock) {
            startupDeadline = deadlines.schedule(this::onStartupTimeout, setupTimeout.toMillis(), TimeUnit.MILLISECONDS);
        }
        try {
            CompletableFuture<WebSocket> connection = builder.buildAsync(uri, this);
            synchronized (sendLock) {
                if (closed) {
                    connection.cancel(true);
                } else {
                    handshake = connection;
                }
            }
            connection.whenComplete((connected, error) -> {
                synchronized (sendLock) {
                    handshake = null;
                    if (error != null) {
                        fail("model_connection_failed", error);
                    }
                }
            });
        } catch (RuntimeException error) {
            fail("model_connection_failed", error);
        }
    }

    @Override
    public SpeechStatus status() {
        return status;
    }

    private String sessionUpdate(SpeechSettings settings) {
        ObjectNode event = event("session.update");
        ObjectNode session = event.putObject("session");
        session.put("type", "realtime");
        session.putArray("output_modalities").add("audio");
        session.put("instructions", settings.instructions());
        ObjectNode audio = session.putObject("audio");
        ObjectNode input = audio.putObject("input");
        input.putObject("format").put("type", "audio/pcm").put("rate", RATE);
        input.putObject("turn_detection").put("type", "server_vad")
                .put("create_response", true).put("interrupt_response", false);
        ObjectNode audioOutput = audio.putObject("output");
        audioOutput.putObject("format").put("type", "audio/pcm").put("rate", RATE);
        audioOutput.put("voice", settings.voice());
        return event.toString();
    }

    @Override
    public boolean offerInput(long generation, PcmPacket packet) {
        if (closed) {
            return false;
        }
        byte[] audio = PcmResampler.convert(packet.pcm16le(), packet.sampleRate(), RATE);
        return enqueue(event("input_audio_buffer.append")
                .put("audio", Base64.getEncoder().encodeToString(audio)).toString(), false);
    }

    @Override
    public void interrupt(long newGeneration) {
        synchronized (sendLock) {
            RealtimePlayback.Interruption stopped = playback.interrupt(newGeneration);
            for (String responseId : stopped.cancelled()) {
                queueCancel(responseId);
            }
            for (RealtimePlayback.Truncation part : stopped.truncated()) {
                queueEvent(truncateEvent(part), true);
            }
            pump();
        }
    }

    @Override
    public void onOpen(WebSocket connected) {
        synchronized (sendLock) {
            if (closed) {
                connected.abort();
                return;
            }
            socket = connected;
            SpeechBackend.trace(output).elapsed("realtime.ws_open", 0, connectingAt, true);
            sending = true;
            send(initialSessionEvent);
        }
        if (!closed) {
            connected.request(1);
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        try {
            if (incoming.length() + data.length() > MAX_EVENT_CHARS) {
                fail("invalid_model_event", null);
                return null;
            }
            incoming.append(data);
            if (last) {
                String complete = incoming.toString();
                incoming.setLength(0);
                onEvent(json.readTree(complete));
            }
        } catch (RuntimeException | java.io.IOException error) {
            LOG.warn("Realtime event was not processed ({})", error.getClass().getSimpleName());
        }
        if (!closed) {
            webSocket.request(1);
        }
        return null;
    }

    private void onEvent(JsonNode event) {
        if (closed) {
            return;
        }
        switch (event.path("type").asText()) {
            case "session.updated" -> {
                synchronized (sendLock) {
                    if (!closed && !configured) {
                        configured = true;
                        cancelStartupDeadline();
                        status = SpeechStatus.READY;
                        SpeechBackend.trace(output).elapsed("realtime.ready", 0, connectingAt, true);
                        pump();
                    }
                }
            }
            case "response.created" -> {
                String responseId = event.path("response").path("id").asText();
                playback.started(responseId);
                if (SpeechBackend.trace(output).enabled() && firstAudioPending.size() < 16) {
                    firstAudioPending.put(responseId, System.nanoTime());
                }
            }
            case "response.content_part.added" -> {
                String type = event.path("part").path("type").asText();
                if ("audio".equals(type) || "output_audio".equals(type)) {
                    registerAudioItem(event.path("response_id").asText(), truncatableItemId(event));
                }
            }
            case "response.output_audio.delta" -> {
                String responseId = event.path("response_id").asText();
                String itemId = truncatableItemId(event);
                Long started = firstAudioPending.remove(responseId);
                if (started != null) {
                    SpeechBackend.trace(output).elapsed("realtime.first_audio_delta", 0, started, true);
                }
                registerAudioItem(responseId, itemId);
                play(responseId, playback.append(responseId, itemId,
                        Base64.getDecoder().decode(event.path("delta").asText())));
            }
            case "response.done" -> {
                JsonNode ended = event.path("response");
                String responseId = ended.path("id").asText();
                String result = ended.path("status").asText();
                boolean completed = "completed".equals(result);
                firstAudioPending.remove(responseId);
                List<RealtimePlayback.PcmFrame> tail = playback.finished(responseId, completed);
                if (tail != null) {
                    if (completed) {
                        if (play(responseId, tail)) {
                            markTurnStatus(SpeechStatus.READY);
                        }
                    } else if ("failed".equals(result) || "incomplete".equals(result)) {
                        markTurnStatus(SpeechStatus.degraded("model_response_" + result));
                    }
                }
            }
            case "input_audio_buffer.speech_started" -> output.interrupt("realtime speech started");
            case "error" -> {
                synchronized (sendLock) {
                    if (!configured) {
                        fail("model_configuration_rejected", null);
                    } else if (!closed) {
                        LOG.warn("Realtime endpoint reported an error");
                    }
                }
            }
            default -> { /* Other events do not change the media path. */ }
        }
    }

    private static String truncatableItemId(JsonNode event) {
        JsonNode index = event.path("content_index");
        // Realtime's truncate request requires content_index 0.
        return index.isIntegralNumber() && index.canConvertToInt() && index.intValue() == 0
                ? event.path("item_id").asText() : "";
    }

    private void registerAudioItem(String responseId, String itemId) {
        synchronized (sendLock) {
            RealtimePlayback.Truncation latePart = playback.registerAudioItem(responseId, itemId);
            if (latePart != null) {
                queueEvent(truncateEvent(latePart), true);
                pump();
            }
        }
    }

    private String truncateEvent(RealtimePlayback.Truncation part) {
        return event("conversation.item.truncate").put("item_id", part.itemId())
                .put("content_index", 0).put("audio_end_ms", part.audioEndMs()).toString();
    }

    private boolean play(String responseId, List<RealtimePlayback.PcmFrame> frames) {
        for (RealtimePlayback.PcmFrame frame : frames) {
            if (!output.offerModelAudio(frame.generation(), frame.pcm(), RATE, frame.transmitted())) {
                synchronized (sendLock) {
                    var overflow = playback.overflow(responseId, frame.generation());
                    if (overflow != RealtimePlayback.Overflow.IGNORED) {
                        markTurnStatus(SpeechStatus.degraded("realtime_playback_overflow"));
                        if (overflow == RealtimePlayback.Overflow.GENERATING) {
                            queueCancel(responseId);
                            pump();
                        }
                    }
                }
                return false;
            }
        }
        return true;
    }

    private void queueCancel(String responseId) {
        queueEvent(event("response.cancel").put("response_id", responseId).toString(), true);
    }

    private ObjectNode event(String type) {
        return json.createObjectNode().put("type", type);
    }

    private boolean enqueue(String event, boolean priority) {
        synchronized (sendLock) {
            boolean queued = queueEvent(event, priority);
            pump();
            return queued;
        }
    }

    private boolean queueEvent(String event, boolean priority) {
        if (closed) {
            return false;
        }
        if (pendingAudio.size() + pendingControls.size() == MAX_QUEUED_EVENTS) {
            if (!pendingAudio.isEmpty()) {
                pendingAudio.removeFirst();
            } else {
                if (priority) {
                    fail("model_control_queue_overflow", null);
                }
                return false;
            }
        }
        (priority ? pendingControls : pendingAudio).addLast(event);
        return true;
    }

    private void pump() {
        if (!closed && configured && !sending) {
            String next = pendingControls.isEmpty() ? pendingAudio.pollFirst() : pendingControls.removeFirst();
            if (next == null) {
                return;
            }
            sending = true;
            send(next);
        }
    }

    private void send(String event) {
        try {
            socket.sendText(event, true).orTimeout(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((ignored, error) -> {
                if (error != null) {
                    fail(error instanceof TimeoutException ? "model_send_timeout" : "model_connection_failed", error);
                    return;
                }
                synchronized (sendLock) {
                    sending = false;
                    pump();
                }
            });
        } catch (RuntimeException error) {
            fail("model_connection_failed", error);
        }
    }

    private void onStartupTimeout() {
        synchronized (sendLock) {
            if (!configured) {
                fail("model_setup_timeout", null);
            }
        }
    }

    private void cancelStartupDeadline() {
        if (startupDeadline != null) {
            startupDeadline.cancel(false);
            startupDeadline = null;
        }
    }

    private void markTurnStatus(SpeechStatus next) {
        synchronized (sendLock) {
            if (configured && !closed) {
                status = next;
            }
        }
    }

    private void fail(String reason, Throwable error) {
        synchronized (sendLock) {
            if (!closed) {
                status = SpeechStatus.unavailable(reason);
                LOG.warn("Realtime connection unavailable ({}{})", reason,
                        error == null ? "" : ": " + error.getClass().getSimpleName());
                close();
            }
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        fail("model_connection_closed", null);
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        fail("model_connection_failed", error);
    }

    @Override
    public void close() {
        synchronized (sendLock) {
            if (closed) {
                return;
            }
            closed = true;
            cancelStartupDeadline();
            pendingAudio.clear();
            pendingControls.clear();
            playback.clear();
            if (handshake != null) {
                handshake.cancel(true);
                handshake = null;
            }
            if (socket != null) {
                socket.abort();
            }
        }
    }

}
