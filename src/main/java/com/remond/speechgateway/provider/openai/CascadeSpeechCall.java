package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CascadeSpeechCall implements SpeechBackend.MeasuredInput {
    private static final Logger LOG = LoggerFactory.getLogger(CascadeSpeechCall.class);
    private static final int TRAILING_SILENCE = 20;
    private static final int MIN_VOICE_FRAMES = 6;
    private static final int TTS_RATE = 24_000;
    private static final int TTS_FRAME_BYTES = TTS_RATE / 50 * 2;

    private final String sessionId;
    private final SpeechSettings settings;
    private final HttpClient http;
    private final ObjectMapper json;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService bodyDeadlines;
    private final Duration bodyTimeout;
    private final int rate;
    private final Output output;
    private final AtomicReference<TurnStatus> turnStatus = new AtomicReference<>(new TurnStatus(1, SpeechStatus.READY));
    private final ByteArrayOutputStream utterance = new ByteArrayOutputStream();
    // These fields are updated only by the owning call's serialized media callbacks.
    private int silence;
    private int voiceFrames;
    private FutureTask<Void> currentTurn;
    private volatile boolean closed;

    CascadeSpeechCall(String sessionId, SpeechSettings settings, HttpClient http, ObjectMapper json,
            ThreadPoolExecutor executor, ScheduledExecutorService bodyDeadlines, Duration bodyTimeout, int rate,
            Output output) {
        this.sessionId = sessionId;
        this.settings = settings;
        this.http = http;
        this.json = json;
        this.executor = executor;
        this.bodyDeadlines = bodyDeadlines;
        this.bodyTimeout = bodyTimeout;
        this.rate = rate;
        this.output = output;
    }

    @Override
    public boolean offerInput(long generation, PcmPacket packet) {
        byte[] audio = packet.pcm16le();
        if (closed || audio.length == 0) {
            return false;
        }
        if (hasVoice(audio)) {
            if (voiceFrames == 0 && ((currentTurn != null && !currentTurn.isDone())
                    || output.hasQueuedModelAudio(generation))) {
                generation = output.interrupt("caller speech");
            }
            voiceFrames++;
            silence = 0;
        } else if (voiceFrames == 0) {
            return false;
        } else {
            silence++;
        }

        utterance.writeBytes(audio);
        if (silence < TRAILING_SILENCE && utterance.size() < rate * 2 * 12) {
            return true;
        }
        byte[] completed = voiceFrames >= MIN_VOICE_FRAMES ? utterance.toByteArray() : null;
        resetTurn();
        if (completed != null) {
            final long completedGeneration = generation;
            FutureTask<Void> turn = new FutureTask<>(() -> perform(completedGeneration, completed), null);
            try {
                executor.execute(turn);
                currentTurn = turn;
            } catch (RejectedExecutionException error) {
                publish(completedGeneration, SpeechStatus.degraded("speech_worker_overloaded"));
                LOG.warn("Speech worker queue is full, dropping the turn");
                return false;
            }
        }
        return true;
    }

    private static boolean hasVoice(byte[] audio) {
        long energy = 0;
        for (int i = 0; i < audio.length; i += 2) {
            short sample = (short) ((audio[i] & 255) | audio[i + 1] << 8);
            energy += (long) sample * sample;
        }
        return energy >= 400L * 400 * (audio.length / 2);
    }

    private void perform(long generation, byte[] audio) {
        String failureReason = "asr_failed";
        try {
            String transcript = transcribe(audio);
            if (closed || Thread.currentThread().isInterrupted()) {
                return;
            }
            if (!transcript.isBlank()) {
                output.transcript(generation, transcript);
                failureReason = "reply_failed";
                String reply = reply(transcript);
                if (!reply.isBlank()) {
                    failureReason = "tts_failed";
                    speak(generation, reply.substring(0, Math.min(reply.length(), 1800)));
                }
            }
            if (!Thread.currentThread().isInterrupted()) {
                publish(generation, SpeechStatus.READY);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            if (!closed && !Thread.currentThread().isInterrupted()) {
                publish(generation, SpeechStatus.degraded(failureReason));
                LOG.warn("Speech turn failed ({})", error.getClass().getSimpleName());
            }
        }
    }

    private String transcribe(byte[] audio) throws IOException, InterruptedException {
        String boundary = UUID.randomUUID().toString();
        byte[] header = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
                + settings.asrModel() + "\r\n--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"turn.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        HttpRequest request = providerRequest("audio/transcriptions")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.concat(
                        HttpRequest.BodyPublishers.ofByteArray(header),
                        HttpRequest.BodyPublishers.ofByteArray(wav(audio, rate)),
                        HttpRequest.BodyPublishers.ofByteArray(end))).build();
        return jsonReply(request);
    }

    private String reply(String transcript) throws IOException, InterruptedException {
        if (settings.replyUrl() == null) {
            return transcript;
        }
        HttpRequest request = HttpRequest.newBuilder(settings.replyUrl()).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("X-Gateway-Session-Id", sessionId)
                .header("X-Gateway-Turn-Id", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("text", transcript))))
                .build();
        return jsonReply(request);
    }

    private String jsonReply(HttpRequest request) throws IOException, InterruptedException {
        return readBody(request, body -> {
            byte[] bytes = body.readNBytes(65_537);
            if (bytes.length > 65_536) {
                throw new IOException("Speech JSON exceeds maximum response size");
            }
            return json.readTree(bytes).path("text").asText("").trim();
        });
    }

    private void speak(long generation, String text) throws IOException, InterruptedException {
        HttpRequest request = providerRequest("audio/speech").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of(
                        "model", settings.ttsModel(), "voice", settings.voice(), "input", text,
                        "response_format", "pcm")))).build();
        readBody(request, body -> {
            for (int i = 0; i < 1500 && !closed; i++) {
                byte[] frame = body.readNBytes(TTS_FRAME_BYTES);
                if (frame.length == 0 || Thread.currentThread().isInterrupted()) {
                    break;
                }
                if ((frame.length & 1) != 0) {
                    throw new IOException("Invalid TTS PCM length");
                }
                // Deliver the final samples in their own RTP frame. Never carry them into the next reply.
                byte[] pcm = frame.length == TTS_FRAME_BYTES ? frame : Arrays.copyOf(frame, TTS_FRAME_BYTES);
                if (!output.offerModelAudio(generation, pcm, TTS_RATE, null)) {
                    throw new IOException("Model playback queue rejected TTS audio");
                }
            }
            return null;
        });
    }

    private <T> T readBody(HttpRequest request, BodyReader<T> reader) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            requireSuccess(response.statusCode());
            // ofInputStream completes the HTTP request at headers. The body needs its own deadline.
            var deadline = bodyDeadlines.schedule(() -> {
                try {
                    body.close();
                } catch (IOException error) {
                    LOG.debug("Failed to close timed-out speech response", error);
                }
            }, bodyTimeout.toMillis(), TimeUnit.MILLISECONDS);
            try {
                return reader.read(body);
            } finally {
                deadline.cancel(false);
            }
        }
    }

    @FunctionalInterface
    private interface BodyReader<T> {
        T read(InputStream body) throws IOException, InterruptedException;
    }

    private HttpRequest.Builder providerRequest(String path) {
        String base = settings.apiBase().toString();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base.replaceFirst("/+$", "") + "/" + path))
                .timeout(Duration.ofSeconds(25));
        if (settings.apiKey() != null && !settings.apiKey().isBlank()) {
            request.header("Authorization", "Bearer " + settings.apiKey());
        }
        return request;
    }

    private static void requireSuccess(int status) throws IOException {
        if (status < 200 || status >= 300) {
            throw new IOException("Speech endpoint returned HTTP " + status);
        }
    }

    private static byte[] wav(byte[] audio, int sampleRate) {
        ByteBuffer result = ByteBuffer.allocate(44 + audio.length).order(ByteOrder.LITTLE_ENDIAN);
        result.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + audio.length);
        result.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(sampleRate).putInt(sampleRate * 2)
                .putShort((short) 2).putShort((short) 16);
        result.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(audio.length).put(audio);
        return result.array();
    }

    @Override
    public void interrupt(long generation) {
        turnStatus.updateAndGet(status -> new TurnStatus(generation, status.speech()));
        resetTurn();
        if (currentTurn != null) {
            currentTurn.cancel(true);
            executor.remove(currentTurn);
            currentTurn = null;
        }
    }

    @Override
    public SpeechStatus status() {
        return turnStatus.get().speech();
    }

    private void publish(long generation, SpeechStatus speech) {
        turnStatus.updateAndGet(status -> status.generation() == generation ? new TurnStatus(generation, speech) : status);
    }

    private record TurnStatus(long generation, SpeechStatus speech) {}

    private void resetTurn() {
        utterance.reset();
        silence = 0;
        voiceFrames = 0;
    }

    @Override
    public void close() {
        closed = true;
        interrupt(0);
    }
}
