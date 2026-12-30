package com.remond.speechgateway.provider.moss;

import static com.remond.speechgateway.provider.moss.MossPlayback.FRAME_BYTES;
import static com.remond.speechgateway.provider.moss.MossPlayback.RATE;
import static com.remond.speechgateway.provider.moss.MossPlayback.require;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MossSpeechCall implements SpeechBackend.MeasuredInput, WebSocket.Listener {
    private static final Logger LOG = LoggerFactory.getLogger(MossSpeechCall.class);
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final long MAX_INPUT_AGE = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long SEND_TIMEOUT = TimeUnit.SECONDS.toNanos(2);
    private static final byte[] SILENCE = new byte[FRAME_BYTES];
    private static final int MAX_TEXT = 128 * 1024;
    private static final int MAX_CONTROL_QUEUE = 128;
    private static final int MAX_RECENT_TRANSCRIPTS = 32;

    private enum Phase { ATTACH, VOICE, SESSION, MEDIA, MIC, READY }

    private final MossSettings settings;
    private final URI endpoint;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final Output output;
    private final Runnable releaseSlot;
    private final ScheduledThreadPoolExecutor loop = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "gateway-moss-call");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean closeRequested = new AtomicBoolean();
    private final ArrayDeque<Input> input = new ArrayDeque<>();
    private final ArrayDeque<Control> controls = new ArrayDeque<>();
    private final StringBuilder incomingText = new StringBuilder();
    private final ByteArrayOutputStream incomingBinary = new ByteArrayOutputStream();
    private final Map<String, String> userTranscripts = new LinkedHashMap<>();
    private final MossPlayback playback;
    private final boolean interpret;
    private final MossCaptions captions;
    private final long startedAt = System.nanoTime();

    private volatile SpeechStatus status = SpeechStatus.CONNECTING;
    private CompletableFuture<WebSocket> handshake;
    private WebSocket socket;
    private ScheduledFuture<?> setupDeadline;
    private ScheduledFuture<?> ticker;
    private Phase phase = Phase.ATTACH;
    private String sessionId = "";
    private long nextTickAt;
    private long sendingSince;
    private boolean terminating;
    private boolean disposed;

    MossSpeechCall(MossSettings settings, HttpClient http, ObjectMapper json, MeterRegistry metrics,
            Output output, Runnable releaseSlot, boolean interpret, TranslationLanguages languages) {
        this.settings = settings;
        endpoint = settings.endpoint(interpret, languages);
        this.json = json;
        this.metrics = metrics;
        this.output = output;
        this.releaseSlot = releaseSlot;
        this.interpret = interpret;
        captions = interpret ? new MossCaptions() : null;
        playback = new MossPlayback(output, this::receipt, metrics, interpret);
        loop.setRemoveOnCancelPolicy(true);
        loop.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        loop.execute(() -> safely(() -> connect(http)));
    }

    private void connect(HttpClient http) {
        if (closeRequested.get()) {
            return;
        }
        setupDeadline = loop.schedule(() -> fail("moss_setup_timeout"), 10, TimeUnit.SECONDS);
        WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8));
        if (MossSettings.present(settings.apiKey())) {
            builder.header("Authorization", "Bearer " + settings.apiKey());
        }
        handshake = builder.buildAsync(endpoint, this);
        handshake.whenComplete((connected, error) -> {
            if (error != null) {
                dispatch(() -> fail(connectionFailure(error)));
            }
        });
    }

    private static String connectionFailure(Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof WebSocketHandshakeException rejected) {
            return switch (rejected.getResponse().statusCode()) {
                case 401, 403 -> "moss_auth_rejected";
                case 402 -> "moss_insufficient_credits";
                case 429 -> "moss_provider_capacity";
                default -> "moss_connect_failed";
            };
        }
        return "moss_connect_failed";
    }

    @Override public SpeechStatus status() { return status; }
    @Override public boolean usesTelephonePcm() { return true; }
    @Override public boolean allowsExternalPlaybackControl() { return false; }

    @Override
    public List<TranslationCaption> translationCaptions() {
        return captions == null ? List.of() : captions.snapshot();
    }

    @Override
    public boolean offerInput(long generation, PcmPacket packet) {
        if (status != SpeechStatus.READY || closeRequested.get() || packet.sampleRate() != 8000) {
            return false;
        }
        byte[] pcm = packet.pcm16le();
        if (pcm.length != 320) {
            return false;
        }
        synchronized (input) {
            if (input.size() == 5) {
                input.removeFirst();
                inputDropped("queue_full");
            }
            input.addLast(new Input(pcm, System.nanoTime()));
        }
        return true;
    }

    @Override
    public void interrupt(long generation) {
        // The call loop advances playback generation after the gateway flushes the RTP queue.
        // Telephone input continues across the interruption.
    }

    private void inputDropped(String reason) {
        metrics.counter("speech.gateway.moss.input_dropped", "reason", reason).increment();
    }

    @Override
    public void onOpen(WebSocket opened) {
        if (closeRequested.get() || !post(() -> {
            if (closeRequested.get()) {
                opened.abort();
                return;
            }
            socket = opened;
            ObjectNode attach = event("attach_session");
            if (!interpret) {
                attach.put("memory_scope", "session");
            }
            enqueue(attach, null);
            opened.request(1);
        })) {
            opened.abort();
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket opened, CharSequence data, boolean last) {
        String fragment = data.toString();
        dispatch(() -> {
            require(incomingText.length() + fragment.length() <= MAX_TEXT, "moss_text_too_large");
            incomingText.append(fragment);
            if (last) {
                JsonNode message = parse(incomingText.toString());
                incomingText.setLength(0);
                receive(message);
            }
            opened.request(1);
        });
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket opened, ByteBuffer data, boolean last) {
        if (data.remaining() > MossPlayback.MAX_PCM_BYTES) {
            dispatch(() -> fail("moss_playback_overflow"));
            return null;
        }
        byte[] fragment = new byte[data.remaining()];
        data.get(fragment);
        dispatch(() -> {
            require(incomingBinary.size() + fragment.length <= MossPlayback.MAX_PCM_BYTES, "moss_playback_overflow");
            incomingBinary.writeBytes(fragment);
            if (last) {
                playback.audio(incomingBinary.toByteArray(), System.nanoTime());
                incomingBinary.reset();
            }
            opened.request(1);
        });
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket opened, ByteBuffer data) {
        opened.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket opened, ByteBuffer data) {
        opened.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket opened, int statusCode, String reason) {
        post(() -> {
            if (terminating) {
                dispose();
            } else {
                fail("moss_disconnected");
            }
        });
        return null;
    }

    @Override
    public void onError(WebSocket opened, Throwable error) {
        post(() -> {
            if (terminating) {
                dispose();
            } else {
                fail("moss_socket_error");
            }
        });
    }

    private JsonNode parse(String payload) {
        try {
            return json.readTree(payload);
        } catch (JsonProcessingException error) {
            throw new MossPlayback.Failure("moss_invalid_json");
        }
    }

    private void receive(JsonNode message) {
        String action = requiredText(message, "action");
        JsonNode data = message.path("data");
        if ("error".equals(action)) {
            fail(phase == Phase.READY ? "moss_provider_error" : "moss_setup_rejected");
            return;
        }
        if ("session.closing".equals(action)) {
            fail("moss_disconnected");
            return;
        }
        if (phase != Phase.READY && phase != Phase.MIC) {
            configure(action, data);
            return;
        }
        long now = System.nanoTime();
        switch (action) {
            case "response.audio.started" -> playback.started(reply(data));
            case "response.audio.context" -> playback.context(reply(data), requiredText(data, "chunk_id"));
            case "response.audio.done" -> playback.done(reply(data), now);
            case "response.audio.stop" -> playback.stop(reply(data), false, now);
            case "response.interrupted" -> playback.interrupted(optionalReply(data), now);
            case "response.ended" -> {
                String result = data.path("status").asText();
                switch (result) {
                    case "aborted", "failed" -> {
                        metrics.counter("speech.gateway.moss.reply_ended", "status", result).increment();
                        var reply = reply(data);
                        if (interpret) {
                            captions.discard(reply.runId());
                        }
                        playback.endedWithoutCompletion(reply, now);
                    }
                    case "completed" ->
                        metrics.counter("speech.gateway.moss.reply_ended", "status", result).increment();
                    default -> {
                        if (interpret) {
                            var reply = reply(data);
                            captions.discard(reply.runId());
                            playback.endedWithoutCompletion(reply, now);
                        }
                    }
                }
            }
            case "input.speech.started" -> metrics.counter("speech.gateway.moss.speech_started").increment();
            case "input.transcript.updated" -> {
                if (interpret) {
                    captions.source(data, false);
                }
            }
            case "input.transcript.done" -> {
                if (interpret) {
                    captions.source(data, true);
                    break;
                }
                String text = data.path("text").asText();
                String turn = data.path("turn").asText();
                boolean first = turn.isEmpty() || !userTranscripts.containsKey(turn);
                if (!turn.isEmpty()) {
                    remember(userTranscripts, turn, text);
                }
                if (first && !text.isBlank()) {
                    output.transcript(playback.generation(), text);
                }
            }
            case "input.transcript.revised" ->
                userTranscripts.replace(data.path("turn").asText(), data.path("text").asText());
            case "output.transcript.updated" -> {
                if (interpret) {
                    captions.translation(data, false);
                }
            }
            case "output.transcript.done" -> {
                if (interpret) {
                    captions.translation(data, true);
                }
                metrics.counter("speech.gateway.moss.model_transcript").increment();
            }
            default -> { }
        }
    }

    private void configure(String action, JsonNode data) {
        switch (action) {
            case "session_attached" -> {
                require(phase == Phase.ATTACH, "moss_invalid_session");
                if (interpret) {
                    sessionId = requiredText(data, "session_id");
                    enqueue(event("media.mode").put("binary_protocol", "tagged-v1"), null);
                    configureMedia();
                    break;
                }
                require(fieldEquals(data, "memory_scope", "session") && fieldEquals(data, "delegation", "none"),
                        "moss_invalid_session");
                sessionId = requiredText(data, "session_id");
                if (MossSettings.present(settings.voiceId())) {
                    phase = Phase.VOICE;
                    enqueue(event("change_voice").put("voice_name", settings.voiceId()), null);
                } else {
                    configurePersona();
                }
            }
            case "voice_changed" -> {
                require(phase == Phase.VOICE && fieldEquals(data, "name", settings.voiceId()), "moss_voice_rejected");
                configurePersona();
            }
            case "session.updated" -> {
                require(phase == Phase.SESSION && fieldEquals(data, "error", ""), "moss_session_rejected");
                configureMedia();
            }
            case "media.configured" -> {
                require(phase == Phase.MEDIA && fieldEquals(data, "error", "")
                        && fieldEquals(data, "playback", "client") && pcmFormat(data.path("input_audio"))
                        && pcmFormat(data.path("output_audio")), "moss_media_rejected");
                phase = Phase.MIC;
                enqueue(event("mic_state").put("enabled", true), this::ready);
            }
            default -> { }
        }
    }

    private void configurePersona() {
        ObjectNode update = event("session.update");
        ObjectNode session = update.putObject("session");
        if (MossSettings.present(settings.personaName()) || MossSettings.present(settings.personaPrompt())) {
            ObjectNode persona = session.putObject("persona");
            putWhenPresent(persona, "name", settings.personaName());
            putWhenPresent(persona, "prompt", settings.personaPrompt());
        }
        putWhenPresent(session, "instructions", settings.instructions());
        if (session.isEmpty()) {
            configureMedia();
        } else {
            phase = Phase.SESSION;
            enqueue(update, null);
        }
    }

    private void configureMedia() {
        phase = Phase.MEDIA;
        ObjectNode config = event("media.configure").put("playback", "client");
        config.putObject("input_audio").put("format", "pcm16");
        config.putObject("output_audio").put("format", "pcm16").put("sample_rate", RATE);
        enqueue(config, null);
    }

    private void ready() {
        phase = Phase.READY;
        status = SpeechStatus.READY;
        setupDeadline.cancel(false);
        metrics.timer("speech.gateway.moss.latency", "stage", "setup")
                .record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        nextTickAt = System.nanoTime();
        ticker = loop.schedule(this::runTick, 0, TimeUnit.NANOSECONDS);
    }

    private void runTick() {
        safely(this::tick);
        if (!closeRequested.get()) {
            long now = System.nanoTime();
            nextTickAt += TICK_NANOS;
            if (nextTickAt <= now) {
                nextTickAt = now + TICK_NANOS;
            }
            ticker = loop.schedule(this::runTick, nextTickAt - now, TimeUnit.NANOSECONDS);
        }
    }

    private void tick() {
        if (closeRequested.get()) {
            return;
        }
        long now = System.nanoTime();
        require(sendingSince == 0 || now - sendingSince < SEND_TIMEOUT, "moss_send_timeout");
        playback.pump(now);
        if (sendingSince != 0 || !controls.isEmpty()) {
            return;
        }
        Input frame;
        synchronized (input) {
            while (!input.isEmpty() && now - input.peekFirst().arrivedAt() >= MAX_INPUT_AGE) {
                input.removeFirst();
                inputDropped("expired");
            }
            frame = input.pollFirst();
        }
        byte[] pcm = frame == null ? SILENCE : PcmResampler.convert(frame.pcm(), 8000, RATE);
        sendingSince = System.nanoTime();
        ByteBuffer payload = interpret
                ? ByteBuffer.allocate(pcm.length + 1).put((byte) 0x00).put(pcm).flip()
                : ByteBuffer.wrap(pcm);
        socket.sendBinary(payload, true)
                .whenComplete((ignored, error) -> dispatch(() -> sent(error, null)));
    }

    private void receipt(MossPlayback.Receipt receipt) {
        ObjectNode message = event(receipt.action()).put("run_id", receipt.reply().runId());
        if (!interpret) {
            message.put("turn_id", receipt.reply().turnId());
        }
        if (receipt.chunk() != null) {
            message.put("chunk_id", receipt.chunk());
        }
        if (receipt.playedMs() != null) {
            if (interpret) {
                message.put("played_audio_ms", Math.round(receipt.playedMs()));
            } else {
                message.put("played_audio_ms", receipt.playedMs());
            }
        }
        enqueue(message, null);
    }

    private void enqueue(ObjectNode message, Runnable written) {
        require(controls.size() < MAX_CONTROL_QUEUE, "moss_control_overflow");
        controls.addLast(new Control(message.toString(), written));
        sendControl();
    }

    private void sendControl() {
        if (sendingSince == 0 && !controls.isEmpty() && !closeRequested.get()) {
            Control control = controls.removeFirst();
            sendingSince = System.nanoTime();
            socket.sendText(control.json(), true)
                    .whenComplete((ignored, error) -> dispatch(() -> sent(error, control.written())));
        }
    }

    private void sent(Throwable error, Runnable written) {
        sendingSince = 0;
        require(error == null, "moss_send_failed");
        if (written != null) {
            written.run();
        }
        sendControl();
    }

    private void dispatch(Runnable action) {
        if (!closeRequested.get()) {
            post(() -> {
                if (!closeRequested.get()) {
                    action.run();
                }
            });
        }
    }

    private boolean post(Runnable action) {
        try {
            loop.execute(() -> safely(action));
            return true;
        } catch (RejectedExecutionException closed) {
            return false;
        }
    }

    private void safely(Runnable action) {
        try {
            action.run();
        } catch (MossPlayback.Failure error) {
            fail(error.getMessage());
        } catch (RuntimeException error) {
            LOG.warn("MOSS call processing failed ({})", error.getClass().getSimpleName());
            fail("moss_internal_error");
        }
    }

    private void fail(String reason) {
        terminate(reason, false);
    }

    @Override
    public void close() {
        if (closeRequested.compareAndSet(false, true)) {
            post(() -> terminate("moss_closed", true));
        }
    }

    private void terminate(String reason, boolean graceful) {
        if (terminating) {
            return;
        }
        terminating = true;
        closeRequested.set(true);
        try {
            playback.discard();
        } finally {
            status = SpeechStatus.unavailable(reason);
            metrics.counter("speech.gateway.moss.closed", "reason", reason).increment();
            LOG.debug("MOSS session {} ended ({})", sessionId, reason);
            if (setupDeadline != null) {
                setupDeadline.cancel(false);
            }
            if (ticker != null) {
                ticker.cancel(false);
            }
            if (handshake != null && socket == null) {
                handshake.cancel(true);
            }
            controls.clear();
            synchronized (input) {
                input.clear();
            }
            incomingText.setLength(0);
            incomingBinary.reset();
            userTranscripts.clear();
            if (socket == null || !graceful) {
                dispose();
            } else {
                loop.schedule(this::dispose, 1, TimeUnit.SECONDS);
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "")
                        .whenComplete((ignored, error) -> {
                            if (error != null) {
                                post(this::dispose);
                            }
                        });
            }
        }
    }

    private void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        try {
            if (socket != null) {
                socket.abort();
            }
        } finally {
            loop.shutdown();
            releaseSlot.run();
        }
    }

    private ObjectNode event(String action) {
        return json.createObjectNode().put("action", action);
    }

    private static boolean pcmFormat(JsonNode value) {
        return fieldEquals(value, "format", "pcm16") && value.path("sample_rate").asInt() == RATE
                && value.path("channels").asInt() == 1 && fieldEquals(value, "framing", "s16le");
    }

    private static boolean fieldEquals(JsonNode data, String field, String expected) {
        return expected.equals(data.path(field).textValue());
    }

    private static String requiredText(JsonNode data, String field) {
        String value = data.path(field).textValue();
        require(value != null && !value.isBlank(), "moss_invalid_event");
        return value;
    }

    private MossPlayback.Reply reply(JsonNode data) {
        return new MossPlayback.Reply(requiredText(data, "run_id"), interpret ? "" : requiredText(data, "turn_id"));
    }

    private static MossPlayback.Reply optionalReply(JsonNode data) {
        String run = data.path("run_id").textValue();
        String turn = data.path("turn_id").textValue();
        return MossSettings.present(run) && MossSettings.present(turn) ? new MossPlayback.Reply(run, turn) : null;
    }

    private static void putWhenPresent(ObjectNode target, String key, String value) {
        if (MossSettings.present(value)) {
            target.put(key, value);
        }
    }

    private static void remember(Map<String, String> store, String key, String text) {
        if (store.size() == MAX_RECENT_TRANSCRIPTS && !store.containsKey(key)) {
            store.remove(store.keySet().iterator().next());
        }
        store.put(key, text);
    }

    private record Control(String json, Runnable written) {}
    private record Input(byte[] pcm, long arrivedAt) {}
}
