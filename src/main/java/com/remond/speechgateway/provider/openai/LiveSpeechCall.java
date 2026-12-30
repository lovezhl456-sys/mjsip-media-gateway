package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.openai.LunaOrderAgent.Message;
import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import com.remond.voice.trace.VoiceTrace;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class LiveSpeechCall implements SpeechBackend.MeasuredInput {
    private static final Logger LOG = LoggerFactory.getLogger(LiveSpeechCall.class);
    private static final int SAMPLE_RATE = 24_000;
    private static final int FRAME_BYTES = SAMPLE_RATE / 50 * 2;
    private static final long FRAME_PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final int MAX_INPUT_FRAMES = 6;
    private static final long MAX_INPUT_AGE_NANOS = MAX_INPUT_FRAMES * FRAME_PERIOD_NANOS;
    // Bound the extra audio retained while a replacement is starting to ten seconds per call.
    private static final int MAX_RECONNECT_INPUT_FRAMES = 10 * 50;
    private static final long MAX_RECONNECT_INPUT_AGE_NANOS = MAX_RECONNECT_INPUT_FRAMES * FRAME_PERIOD_NANOS;
    private static final long RECONNECT_INPUT_SETTLING_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int MAX_RECONNECT_BATCH_FRAMES = 4;
    private static final int SEND_TIMEOUT_SECONDS = 2;
    private static final int MAX_EVENT_CHARS = 512 * 1024;
    private static final String START_ID = "start";
    private static final String CLOSE_ID = "close";
    private static final byte[] SILENCE = new byte[FRAME_BYTES];

    private final String callId;
    private final ObjectMapper json;
    private final LiveSettings settings;
    private final HttpClient http;
    private final Duration setupTimeout;
    private final Output output;
    private final VoiceTrace.Call timing;
    private long lastInputTrace;
    private final ScheduledExecutorService deadlines;
    private final LiveAudioClock.Lane audioLane;
    private final String silenceEvent;
    private final LivePlayback playback;
    private final LiveClientDialogue client;
    private final LiveProbeTrace probe;
    private final ConcurrentLinkedQueue<String> clientCommands = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<InputAudioFrame> inputAudio = new ArrayDeque<>();
    private final ByteBuffer inputFrame = ByteBuffer.allocate(FRAME_BYTES);
    private long inputFrameCapturedAt;
    private volatile Upstream upstream;
    private volatile long generation = 1;
    private volatile SpeechStatus status = SpeechStatus.CONNECTING;
    private CompletableFuture<WebSocket> handshake;
    private ScheduledFuture<?> deadline;
    private ScheduledFuture<?> inputClock;
    private long nextInputTick;
    private WebSocket socket;
    private String sessionCommand;
    private boolean sending;
    private boolean started;
    private boolean replacing;
    private boolean inputPausedForCut;
    private boolean recoveringInput;
    private long inputCutNanos;
    private long lastRecoverySendNanos;
    private long lastRecoveryCycle = PcmPacket.UNKNOWN_MEDIA_CYCLE;
    private long recoveryReadyNanos;
    private boolean closing;
    private long closeRequestedAt;
    private boolean terminated;
    private int delegated;
    private int completed;

    LiveSpeechCall(LiveSettings settings, HttpClient http, ObjectMapper json, Output output,
            ScheduledExecutorService deadlines, LiveAudioClock.Lane audioLane, Duration setupTimeout, String callId,
            LunaOrderAgent agent, AlibabaPcmSpeech tts, LiveClientDialogue.Workers workers) {
        this.json = json;
        this.settings = settings;
        this.http = http;
        this.setupTimeout = setupTimeout;
        this.output = output;
        this.timing = SpeechBackend.trace(output);
        this.deadlines = deadlines;
        this.audioLane = audioLane;
        this.callId = callId;
        probe = agent != null && callId.matches("probe-[a-f0-9]{32}") ? new LiveProbeTrace() : null;
        playback = agent == null ? null : new LivePlayback(callId, output, () -> generation, deadlines,
                this::appendClientUpdate, probe);
        client = agent == null ? null : new LiveClientDialogue(callId, playback, agent::reply,
                (text, trace, gen) -> trace.enabled() ? tts.synthesize(text, trace, gen) : tts.synthesize(text),
                workers, deadlines, probe, timing, () -> generation);
        silenceEvent = audioEvent(SILENCE);
        Upstream initial = new Upstream(buildStartEvent(List.of(), false));
        upstream = initial;
        synchronized (this) {
            scheduleSetup(initial);
            connect(initial);
        }
    }

    private void scheduleSetup(Upstream attempt) {
        deadline = deadlines.schedule(() -> onSetupTimeout(attempt), setupTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private synchronized void connect(Upstream attempt) {
        if (upstream != attempt || closing || terminated) {
            return;
        }
        try {
            long remaining = setupTimeout.toNanos() - (System.nanoTime() - attempt.setupOwner.setupBegan);
            if (remaining <= 0) {
                onSetupTimeout(attempt);
                return;
            }
            Duration connectBudget = Duration.ofNanos(Math.min(TimeUnit.SECONDS.toNanos(8), remaining));
            attempt.handshakeBegan = System.nanoTime();
            WebSocket.Builder builder = http.newWebSocketBuilder().connectTimeout(connectBudget);
            if (settings.officialEndpoint()) {
                builder.header("Authorization", "Bearer " + settings.apiKey());
            }
            handshake = builder.buildAsync(settings.endpoint(), attempt);
            handshake.whenComplete((connected, error) -> onHandshake(attempt, connected, error));
        } catch (RuntimeException error) {
            onHandshake(attempt, null, error);
        }
    }

    private synchronized void onHandshake(Upstream attempt, WebSocket connected, Throwable error) {
        if (upstream != attempt || terminated) {
            if (connected != null) {
                connected.abort();
            }
            return;
        }
        handshake = null;
        if (error != null && !inputPausedForCut) {
            attempt.endHandshake(false);
            Throwable cause = error instanceof CompletionException ? error.getCause() : error;
            if (cause instanceof HttpTimeoutException && attempt == attempt.setupOwner && socket == null
                    && !closing && System.nanoTime() - attempt.setupBegan < setupTimeout.toNanos()) {
                // No session.start was sent. Retire this listener and keep the original setup deadline.
                Upstream retry = new Upstream(attempt.startEvent, attempt);
                upstream = retry;
                LOG.info("Retrying timed-out Live WebSocket handshake for call {}", callId);
                connect(retry);
                return;
            }
            String detail = cause instanceof WebSocketHandshakeException rejected
                    ? "HTTP " + rejected.getResponse().statusCode() : cause.getClass().getSimpleName();
            fail("live_connection_failed", detail);
        }
    }

    private synchronized void onSetupTimeout(Upstream attempt) {
        if (upstream != null && upstream.setupOwner == attempt.setupOwner && !started && !inputPausedForCut) {
            fail("live_setup_timeout", "");
        }
    }

    private String buildStartEvent(List<Message> history, boolean resumed) {
        ObjectNode event = event("session.start").put("event_id", START_ID);
        ObjectNode session = event.putObject("session");
        session.put("model", "gpt-live-1").put("instructions", """
                你是电话订单测试助手，用普通话回答。把核对、长清单、改约、备注请求都委托给后端，
                依据后端结果口头回答。读长清单时逐项读清楚。用户插话时停下并听完，优先回答新请求。
                用户先开口。直接回答本轮请求。核对、改约或追加备注只说一句。改约时复述准确时间和地址。
                确认备注时先说备注原话。被打断的清单到此结束，只有用户重新要求时才继续读。
                不重复上一轮答案，不追问用户还有什么事。只处理模拟订单。
                """);
        ObjectNode audio = session.putObject("audio");
        audio.putObject("format").put("type", "audio/pcm").put("rate", SAMPLE_RATE);
        audio.putObject("output").put("voice", "marin");
        ObjectNode delegation = session.putObject("delegation").put("acknowledgement_delay_ms", 800);
        if (client != null) {
            session.put("instructions", """
                    你是电话订单测试助手，用普通话直接回答问候。用户先开口。
                    用户要求核对订单、读清单、改约或添加备注时，Generate <|SpawnThinking|> 发起新委派。
                    外部坐席会直接向用户说业务结果。等待时可简短说“我帮您处理”，然后听用户，不自己报订单结果。
                    外部坐席播报期间保持听用户。用户明确提出新业务要求或改口，例如“等一下，改到星期日”，
                    马上 Generate <|SpawnThinking|> 开新委派；外部旧播报会由网关停掉，不需要等它播完。
                    单纯的“嗯”“哦”“好的”等附和，保持听，不委派，不出话，不打断。
                    收到已播或已打断通知后，记住已说过的内容，不重复业务回复，不继续旧清单。
                    只有用户主动要求再说一次时才重新处理。只处理当前模拟通话。
                    """);
            delegation.put("type", "client");
            if (resumed) {
                var input = session.putArray("input");
                for (Message message : history) {
                    input.addObject().put("type", "message").put("role", message.role())
                            .putArray("content").addObject()
                            .put("type", "assistant".equals(message.role()) ? "output_text" : "input_text")
                            .put("text", message.content());
                }
                input.addObject().put("type", "message").put("role", "developer")
                        .putArray("content").addObject().put("type", "input_text")
                        .put("text", "此前播报已经结束。只处理接下来收到的用户语音，不重播历史或继续被打断的请求。");
            }
            return event.toString();
        }
        ObjectNode responses = delegation.put("type", "responses").putObject("responses");
        responses
                .put("model", "gpt-6-luna").put("instructions", """
                        处理虚构订单 QX7042，初始为周五下午三点半送到三号楼。
                        根据当前会话中的请求核对订单、整理清单、确认最近一次改约和追加备注。
                        用户要求读清单时，逐项给出两台白色空气净化器、三盒替换滤芯、一套墙面安装支架、
                        两根三米长的延长线、四盒无香清洁布、五个电缆收纳夹和六块备用密封垫，供语音助手按顺序朗读。
                        保留最近一次确认的时间地址与送货备注。每次只返回当前请求需要口头确认的信息。
                        无须工具，所有变更仅供本次模拟。
                        """);
        responses.putObject("reasoning").put("effort", "none");
        return event.toString();
    }

    @Override
    public List<LiveProbeEvent> liveProbeEvents() {
        return probe == null ? List.of() : probe.snapshot();
    }

    @Override
    public SpeechStatus status() {
        return status;
    }

    @Override
    public boolean usesTelephonePcm() {
        return true;
    }

    @Override
    public synchronized boolean offerInput(long currentGeneration, PcmPacket packet) {
        if ((!started && !replacing) || closing || terminated) {
            return false;
        }
        generation = currentGeneration;
        long capturedAt = packet.timestampNs();
        if (recoveringInput && capturedAt - inputCutNanos < 0) {
            audioLane.inputDropped(1);
            return false;
        }
        long now = System.nanoTime();
        long maxAge = recoveringInput ? MAX_RECONNECT_INPUT_AGE_NANOS : MAX_INPUT_AGE_NANOS;
        if (now - capturedAt >= maxAge) {
            audioLane.inputDropped(1);
            return false;
        }
        if (inputFrame.position() != 0 && now - inputFrameCapturedAt >= maxAge) {
            inputFrame.clear();
            audioLane.inputDropped(1);
        }
        byte[] pcm = packet.sampleRate() == 8000 ? PcmResampler.telephoneToLive(packet.pcm16le())
                : PcmResampler.convert(packet.pcm16le(), packet.sampleRate(), SAMPLE_RATE);
        long cycle = pcm.length == FRAME_BYTES && inputFrame.position() == 0
                ? packet.mediaCycle() : PcmPacket.UNKNOWN_MEDIA_CYCLE;
        int offset = 0;
        while (offset < pcm.length) {
            if (inputFrame.position() == 0 || capturedAt - inputFrameCapturedAt < 0) {
                inputFrameCapturedAt = capturedAt;
            }
            int copy = Math.min(inputFrame.remaining(), pcm.length - offset);
            inputFrame.put(pcm, offset, copy);
            offset += copy;
            if (!inputFrame.hasRemaining()) {
                if (recoveringInput && inputAudio.size() >= MAX_RECONNECT_INPUT_FRAMES) {
                    audioLane.inputDropped(1);
                    long overflow = System.nanoTime();
                    timing.measure("live.recovery_queue_full", generation, overflow, overflow, false);
                    fail("live_reconnect_input_overflow", "");
                    return false;
                }
                if (!recoveringInput && inputAudio.size() == MAX_INPUT_FRAMES) {
                    inputAudio.removeFirst();
                    audioLane.inputDropped(1);
                }
                inputAudio.addLast(new InputAudioFrame(inputFrame.array().clone(), inputFrameCapturedAt, cycle));
                inputFrame.clear();
            }
        }
        return true;
    }

    private synchronized void tickInputAudio(Upstream attempt) {
        if (upstream != attempt || closing || terminated) {
            return;
        }
        long now = System.nanoTime();
        long lateness = Math.max(0, now - nextInputTick);
        audioLane.late(lateness);
        sendAudioFrame();
        if (closing || terminated) {
            return;
        }

        long afterSend = System.nanoTime();
        long missed = Math.max(0, afterSend - nextInputTick) / FRAME_PERIOD_NANOS;
        if (missed > 0) {
            audioLane.missed(missed);
            // A pause cannot be recovered by sending several back-to-back audio frames.
            nextInputTick = afterSend + FRAME_PERIOD_NANOS;
        } else {
            nextInputTick += FRAME_PERIOD_NANOS;
        }
        scheduleInputTick(Math.max(0, nextInputTick - afterSend));
    }

    private boolean scheduleInputTick(long delayNanos) {
        try {
            Upstream attempt = upstream;
            inputClock = audioLane.schedule(() -> tickInputAudio(attempt), delayNanos);
            return true;
        } catch (RejectedExecutionException stopped) {
            fail("live_audio_clock_unavailable", "");
            return false;
        }
    }

    private void cancelInputClock() {
        if (inputClock != null) {
            inputClock.cancel(false);
            inputClock = null;
        }
    }

    private void sendAudioFrame() {
        if (inputPausedForCut) {
            return;
        }
        sendNextCommand();
        if (socket == null || closing || terminated) {
            return;
        }
        if (sending) {
            // Keep PCM in the bounded input queue. Never queue a missed send tick.
            audioLane.sendDropped();
            return;
        }
        InputAudioFrame frameForTrace = inputAudio.peekFirst();
        if (timing.enabled() && frameForTrace != null) {
            long now = System.nanoTime();
            if (lastInputTrace == 0 || now - lastInputTrace >= 250_000_000L) {
                lastInputTrace = now;
                timing.measure(recoveringInput ? "live.recovery_input_submit" : "live.input_submit",
                        generation, frameForTrace.capturedAt(), now, true);
            }
        }
        if (recoveringInput) {
            sendRecoveryAudio();
        } else {
            discardExpiredInput();
            InputAudioFrame frame = inputAudio.pollFirst();
            send(frame == null ? silenceEvent : audioEvent(frame.pcm()));
        }
    }

    private void sendRecoveryAudio() {
        long now = System.nanoTime();
        if (inputAudio.isEmpty()) {
            if (lastRecoveryCycle != PcmPacket.UNKNOWN_MEDIA_CYCLE) {
                lastRecoveryCycle++;
            }
            finishRecoveryIfSettled(now);
            send(silenceEvent);
            return;
        }
        long elapsed = lastRecoverySendNanos == 0 ? FRAME_PERIOD_NANOS : now - lastRecoverySendNanos;
        int limit = (int) Math.min(MAX_RECONNECT_BATCH_FRAMES, Math.max(2, elapsed / (FRAME_PERIOD_NANOS / 2)));
        lastRecoverySendNanos = now;
        byte[] first = pollRecoveryFrame();
        if (inputAudio.isEmpty()) {
            finishRecoveryIfSettled(now);
            send(audioEvent(first));
            return;
        }
        byte[] batch = Arrays.copyOf(first, limit * FRAME_BYTES);
        int count = 1;
        while (count < limit && !inputAudio.isEmpty()) {
            System.arraycopy(pollRecoveryFrame(), 0, batch, count * FRAME_BYTES, FRAME_BYTES);
            count++;
        }
        finishRecoveryIfSettled(now);
        byte[] payload = count == limit ? batch : Arrays.copyOf(batch, count * FRAME_BYTES);
        send(audioEvent(payload));
    }

    private byte[] pollRecoveryFrame() {
        var next = inputAudio.getFirst();
        long gap = next.mediaCycle() - lastRecoveryCycle - 1;
        // During a handshake the normal silence ticks stop. Restore missing media cycles so
        // that draining buffered speech cannot join two words across a telephone pause.
        if (lastRecoveryCycle != PcmPacket.UNKNOWN_MEDIA_CYCLE && gap > 0 && gap < MAX_RECONNECT_INPUT_FRAMES) {
            lastRecoveryCycle++;
            return SILENCE;
        }
        lastRecoveryCycle = next.mediaCycle();
        return inputAudio.removeFirst().pcm();
    }

    private void finishRecoveryIfSettled(long now) {
        // Media callbacks can still be arriving after the new socket first becomes ready.
        if (inputAudio.isEmpty() && now - recoveryReadyNanos >= RECONNECT_INPUT_SETTLING_NANOS) {
            timing.measure("live.recovery_drain", generation, inputCutNanos, now, true);
            recoveringInput = false;
        }
    }

    private void discardExpiredInput() {
        long now = System.nanoTime();
        int stale = 0;
        while (!inputAudio.isEmpty() && now - inputAudio.getFirst().capturedAt() >= MAX_INPUT_AGE_NANOS) {
            inputAudio.removeFirst();
            stale++;
        }
        if (stale > 0) {
            audioLane.inputDropped(stale);
        }
    }

    @Override
    public String externalInterruptConflict() {
        // Live audio deltas have no response boundary for filtering cancelled output.
        return client == null ? "live_interrupt_unsupported" : null;
    }

    @Override
    public void interrupt(long newGeneration) {
        // The Live model handles natural interruptions. Keep both audio directions open.
        generation = newGeneration;
    }

    @Override
    public synchronized void discardTelephoneInputBefore(long cutNanos) {
        inputAudio.removeIf(frame -> frame.capturedAt() - cutNanos < 0);
        if (inputFrame.position() != 0 && inputFrameCapturedAt - cutNanos < 0) {
            inputFrame.clear();
        }
        inputPausedForCut = client != null;
        if (inputPausedForCut) {
            recoveringInput = true;
            inputCutNanos = cutNanos;
            lastRecoverySendNanos = 0;
            lastRecoveryCycle = PcmPacket.UNKNOWN_MEDIA_CYCLE;
        }
    }

    @Override
    public long interruptExternally(LongSupplier advanceGeneration) {
        if (client == null) {
            return advanceGeneration.getAsLong();
        }
        synchronized (client) {
            synchronized (playback) {
                long next = client.interruptExternally(advanceGeneration);
                replaceUpstream(client.resetUpstream());
                return next;
            }
        }
    }

    private void replaceUpstream(List<Message> history) {
        CompletableFuture<WebSocket> formerHandshake;
        WebSocket formerSocket;
        Upstream next = new Upstream(buildStartEvent(history, true));
        synchronized (this) {
            if (closing || terminated) {
                return;
            }
            formerHandshake = handshake;
            formerSocket = socket;
            upstream = next;
            lastInputTrace = 0;
            handshake = null;
            socket = null;
            started = false;
            replacing = true;
            inputPausedForCut = false;
            sending = false;
            sessionCommand = null;
            clientCommands.clear();
            cancelInputClock();
            deadline.cancel(false);
            status = SpeechStatus.degraded("live_reconnecting");
            try {
                scheduleSetup(next);
            } catch (RejectedExecutionException stopped) {
                fail("live_reconnect_unavailable", "");
            }
        }
        // Retire immediately so the factory stopping its executor cannot strand the old socket.
        retire(formerHandshake, formerSocket);
        try {
            deadlines.execute(() -> connect(next));
        } catch (RejectedExecutionException stopped) {
            upstreamFailed(next, "live_reconnect_unavailable", "");
        }
    }

    private static void retire(CompletableFuture<WebSocket> opening, WebSocket socket) {
        if (opening != null) {
            opening.cancel(true);
        }
        if (socket != null) {
            socket.abort();
        }
    }

    private synchronized void opened(Upstream attempt, WebSocket webSocket) {
        if (upstream != attempt || terminated || closing) {
            webSocket.abort();
            return;
        }
        socket = webSocket;
        attempt.endHandshake(true);
        attempt.openedAt = System.nanoTime();
        sessionCommand = attempt.startEvent;
        sendNextCommand();
        webSocket.request(1);
    }

    private synchronized void sendNextCommand() {
        if (socket == null || sending || terminated || (inputPausedForCut && !closing)) {
            return;
        }
        String next = sessionCommand;
        if (next != null) {
            sessionCommand = null;
        } else if (started && !closing) {
            next = clientCommands.poll();
        }
        if (next != null) {
            send(next);
        }
    }

    private void send(String event) {
        Upstream attempt = upstream;
        long writeStart = timing.enabled() ? System.nanoTime() : 0;
        // Once closing starts, only the session.close command can enter send().
        boolean closeWrite = closing && closeRequestedAt != 0;
        if (closeWrite) {
            timing.measure("live.close_submit", generation, closeRequestedAt, writeStart, true);
        }
        sending = true;
        try {
            socket.sendText(event, true).orTimeout(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .whenComplete((sent, error) -> afterSend(attempt, writeStart, closeWrite, error));
        } catch (RuntimeException error) {
            afterSend(attempt, writeStart, closeWrite, error);
        }
    }

    private synchronized void afterSend(Upstream attempt, long writeStart, boolean closeWrite, Throwable error) {
        if (closeWrite) {
            // The peer can acknowledge before the JDK write callback acquires the call lock.
            timing.elapsed("live.close_write", generation, writeStart, error == null);
        }
        if (upstream != attempt || terminated) {
            return;
        }
        sending = false;
        if (error != null && writeStart != 0) {
            timing.elapsed("live.ws_write_failed", generation, writeStart, false);
        }
        if (error == null) {
            sendNextCommand();
        } else if (!inputPausedForCut || closing) {
            String reason = error instanceof TimeoutException ? "live_send_timeout" : "live_send_failed";
            fail(reason, error.getClass().getSimpleName());
        }
    }

    private void receive(Upstream attempt, JsonNode message) {
        if (client == null) {
            if (upstream == attempt) {
                receiveCurrent(attempt, message);
            }
            return;
        }
        // An external cut holds the same dialogue monitor before advancing media generation.
        synchronized (client) {
            if (upstream == attempt) {
                receiveCurrent(attempt, message);
            }
        }
    }

    private void receiveCurrent(Upstream attempt, JsonNode message) {
        String type = message.path("type").asText();
        switch (type) {
            case "session.started" -> markReady(message.path("session"));
            case "session.output_audio.delta" -> play(attempt, message.path("delta").asText());
            case "session.delegation.created" -> {
                if (client == null) {
                    countResponsesDelegation(message);
                } else {
                    client.delegated(message);
                }
            }
            case "session.input_transcript.delta" -> {
                if (client != null) {
                    client.transcript(message);
                }
            }
            case "session.instructions.appended" -> {
                if (playback != null) {
                    playback.acknowledged(message.path("client_event_id").asText());
                }
            }
            case "response.event" -> countResponsesCompletion(message);
            case "session.closed" -> markClosed();
            case "error" -> receiveError(message);
            default -> { }
        }
    }

    private synchronized void markReady(JsonNode session) {
        if (closing || terminated || started) {
            return;
        }
        if (session.path("id").asText().isBlank() || !"gpt-live-1".equals(session.path("model").asText())) {
            fail("invalid_live_session", "");
            return;
        }
        started = true;
        upstream.endSetup(true);
        replacing = false;
        deadline.cancel(false);
        nextInputTick = System.nanoTime();
        if (recoveringInput) {
            recoveryReadyNanos = nextInputTick;
        }
        if (scheduleInputTick(0)) {
            status = SpeechStatus.READY;
            LOG.info("OpenAI Live ready for call {}", callId);
        }
    }

    private void play(Upstream attempt, String delta) {
        long current = generation;
        synchronized (this) {
            if (!started || closing || terminated) {
                return;
            }
        }
        ByteBuffer outputFrame = attempt.outputFrame;
        byte[] pcm = Base64.getDecoder().decode(delta);
        if (playback != null && !playback.liveAvailable()) {
            outputFrame.clear();
            return;
        }
        if ((pcm.length & 1) != 0) {
            throw new IllegalArgumentException("Expected complete Live PCM samples");
        }
        if (pcm.length > 0 && attempt.lastDeltaGeneration != current) {
            attempt.lastDeltaGeneration = current;
            timing.mark("live.accepted_output_delta", current);
        }
        if (attempt.frameGeneration != current) {
            outputFrame.clear();
            attempt.frameGeneration = current;
        }
        int offset = 0;
        while (offset < pcm.length) {
            int copy = Math.min(outputFrame.remaining(), pcm.length - offset);
            outputFrame.put(pcm, offset, copy);
            offset += copy;
            if (!outputFrame.hasRemaining()) {
                // Do not hold the send lock while entering the gateway media path.
                byte[] frame = outputFrame.array().clone();
                if (playback == null) {
                    output.play(current, frame, SAMPLE_RATE);
                } else {
                    playback.liveFrame(current, frame, SAMPLE_RATE);
                }
                outputFrame.clear();
            }
        }
    }

    private synchronized void countResponsesDelegation(JsonNode message) {
        if ("responses".equals(message.path("delegation").path("target").asText())) {
            delegated++;
            LOG.info("OpenAI Live Responses delegated call {} count {}", callId, delegated);
        }
    }

    private synchronized void countResponsesCompletion(JsonNode message) {
        if ("response.completed".equals(message.path("event").path("type").asText())) {
            completed++;
            LOG.info("OpenAI Live Responses completed call {} count {}", callId, completed);
        }
    }

    private synchronized void receiveError(JsonNode message) {
        String code = message.path("error").path("code").asText();
        String detail = code.matches("[a-z0-9_]{1,80}") ? code : "unspecified";
        if (!started || "responses_validation_failed".equals(code)
                || CLOSE_ID.equals(message.path("error").path("client_event_id").asText())) {
            fail("live_command_rejected", detail);
        } else if (!terminated) {
            LOG.warn("OpenAI Live command rejected for call {} ({})", callId, detail);
        }
    }

    private synchronized void markClosed() {
        if (terminated) {
            return;
        }
        if (!closing) {
            status = SpeechStatus.unavailable("live_session_closed");
        }
        if (closeRequestedAt != 0) {
            timing.elapsed("live.close_confirm", generation, closeRequestedAt, true);
        }
        LOG.info("OpenAI Live finalized call {} delegated {} completed {}", callId, delegated, completed);
        WebSocket active = socket;
        finish();
        if (active != null) {
            active.sendClose(WebSocket.NORMAL_CLOSURE, "")
                    .orTimeout(1, TimeUnit.SECONDS).whenComplete((sent, error) -> active.abort());
        }
    }

    private synchronized void upstreamFailed(Upstream attempt, String reason, String detail) {
        if (upstream == attempt && (!inputPausedForCut || closing)) {
            fail(reason, detail);
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
        closeLive();
    }

    private synchronized void closeLive() {
        if (closing || terminated) {
            return;
        }
        closing = true;
        cancelInputClock();
        if (!started) {
            abort();
            return;
        }
        try {
            deadline = deadlines.schedule(() -> fail("live_close_timeout", ""), 5, TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopped) {
            abort();
            return;
        }
        sessionCommand = event("session.close").put("event_id", CLOSE_ID).toString();
        if (timing.enabled()) {
            closeRequestedAt = System.nanoTime();
        }
        sendNextCommand();
    }

    private synchronized void fail(String reason, String detail) {
        if (terminated) {
            return;
        }
        if (closeRequestedAt != 0) {
            timing.elapsed("live.close_confirm", generation, closeRequestedAt, false);
        }
        if (!started && upstream != null) {
            upstream.endHandshake(false);
            upstream.endSetup(false);
        } else {
            long now = System.nanoTime();
            timing.measure("live.failed", generation, now, now, false);
        }
        status = SpeechStatus.unavailable(reason);
        LOG.warn("OpenAI Live call {} ended: {} {}", callId, reason, detail);
        abort();
    }

    private void abort() {
        WebSocket active = socket;
        finish();
        if (active != null) {
            active.abort();
        }
    }

    private void finish() {
        terminated = true;
        upstream = null;
        sessionCommand = null;
        inputAudio.clear();
        inputFrame.clear();
        clientCommands.clear();
        deadline.cancel(false);
        cancelInputClock();
        if (handshake != null) {
            handshake.cancel(true);
            handshake = null;
        }
        socket = null;
        if (client != null && !closing) {
            // Drop the WebSocket lock before crossing into the playback/state lock.
            try {
                deadlines.execute(client::close);
            } catch (RejectedExecutionException stopped) {
                CompletableFuture.runAsync(client::close);
            }
        }
    }

    private void appendClientUpdate(String type, String eventId, String delegationId, String content) {
        clientCommands.add(event(type).put("event_id", eventId).put("delegation_id", delegationId)
                .put("content", content).toString());
        try {
            // Playback may hold its own lock here. Let the control executor start the write.
            deadlines.execute(this::sendNextCommand);
        } catch (RejectedExecutionException stopped) {
            // Factory shutdown also stops the audio clock and the connection.
        }
    }

    private String audioEvent(byte[] pcm) {
        return event("session.input_audio.append")
                .put("audio", Base64.getEncoder().encodeToString(pcm)).toString();
    }

    private ObjectNode event(String type) {
        return json.createObjectNode().put("type", type);
    }

    private final class Upstream implements WebSocket.Listener {
        private long handshakeBegan;
        private long openedAt;
        private final String startEvent;
        private final Upstream setupOwner;
        private final long setupBegan = System.nanoTime();
        private long lastDeltaGeneration;
        private final StringBuilder incoming = new StringBuilder();
        private final ByteBuffer outputFrame = ByteBuffer.allocate(FRAME_BYTES);
        private long frameGeneration = -1;

        Upstream(String startEvent) {
            this(startEvent, null);
        }

        Upstream(String startEvent, Upstream firstAttempt) {
            this.startEvent = startEvent;
            this.setupOwner = firstAttempt == null ? this : firstAttempt;
        }

        // Accessed only while holding the enclosing call's lock.
        private void endHandshake(boolean success) {
            if (handshakeBegan != 0) {
                timing.elapsed("live.ws_open", generation, handshakeBegan, success);
                handshakeBegan = 0;
            }
        }

        private void endSetup(boolean success) {
            long now = System.nanoTime();
            if (openedAt != 0) {
                timing.measure("live.await_started", generation, openedAt, now, success);
                openedAt = 0;
            }
            timing.measure(replacing ? "live.reconnect" : "live.ready",
                    generation, setupOwner.setupBegan, now, success);
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            opened(this, webSocket);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (upstream != this) {
                return CompletableFuture.completedFuture(null);
            }
            if (data.length() > MAX_EVENT_CHARS - incoming.length()) {
                upstreamFailed(this, "live_event_too_large", "");
                return CompletableFuture.completedFuture(null);
            }
            incoming.append(data);
            if (last) {
                try {
                    receive(this, json.readTree(incoming.toString()));
                } catch (Exception error) {
                    upstreamFailed(this, "invalid_live_event", error.getClass().getSimpleName());
                } finally {
                    incoming.setLength(0);
                }
            }
            if (upstream == this) {
                webSocket.request(1);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            upstreamFailed(this, "live_connection_closed", "WebSocket " + statusCode);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            upstreamFailed(this, "live_connection_failed", error.getClass().getSimpleName());
        }
    }

    private record InputAudioFrame(byte[] pcm, long capturedAt, long mediaCycle) {}
}
