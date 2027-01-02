package com.remond.speechgateway.provider.streaming;

import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.tencent.asrv2.SpeechRecognizer;
import com.tencent.asrv2.SpeechRecognizerRequest;
import com.tencent.asrv2.SpeechRecognizerResponse;
import com.tencent.asrv2.SpeechRecognizerResult;
import com.tencent.core.ws.Credential;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StreamingSpeechCall implements SpeechBackend.MeasuredInput, ReplyTurn.Owner {
    private static final Logger LOG = LoggerFactory.getLogger(StreamingSpeechCall.class);
    private static final int RATE = StreamingResources.RATE;
    private static final int PCM_FRAME = StreamingResources.PCM_FRAME;
    private static final int FRAMES_PER_PACKET = 10;
    private static final int MAX_AUDIO_FRAMES = 20;
    private static final long PACKET_MS = 200;
    private static final int MAX_RECONNECTS = 2;
    private static final int MAX_OPEN_SENTENCES = 32;
    private static final int RECENT_SENTENCE_ENDS = 64;
    // Allow a full Tencent VAD segment (up to 60 seconds) plus time for its result.
    private static final long SENTENCE_END_TIMEOUT_MS = 75_000;
    private final StreamingResources service;
    private final java.util.function.Consumer<StreamingSpeechCall> removed;
    private final String sessionId;
    private final Output output;
    private final OrderLookup orderLookup;
    private final ScheduledThreadPoolExecutor loop;
    // Serialize input cuts with frame admission and packet assembly, without holding the lock during SDK calls.
    private final Object inputLock = new Object();
    private final ArrayDeque<InputFrame> audio = new ArrayDeque<>(MAX_AUDIO_FRAMES);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong currentGeneration = new AtomicLong(1);
    private volatile SpeechStatus status = SpeechStatus.CONNECTING;
    private Recognition recognition;
    private ReplyTurn turn;
    private long generation = 1;
    private long minimumInputGeneration = 1;
    private long minimumAsrStart;
    private long latestFinal = -1;
    private int reconnects;
    private boolean connectedBefore;
    private boolean welcomed;

    StreamingSpeechCall(StreamingResources service, String sessionId, Output output,
                        java.util.function.Consumer<StreamingSpeechCall> removed) {
        this.removed = removed;
        this.service = service;
        this.sessionId = sessionId;
        this.output = output;
        this.orderLookup = service.isOrderLookup() ? new OrderLookup() : null;
        loop = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "gateway-streaming-speech");
            thread.setDaemon(true);
            return thread;
        });
        loop.setRemoveOnCancelPolicy(true);
        loop.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    void start() {
        dispatch(this::connect);
    }

    @Override
    public boolean usesTelephonePcm() {
        return true;
    }

    @Override
    public void answered() {
        if (orderLookup != null) {
            dispatch(() -> after(500, () -> {
                if (!welcomed && !closed.get()) {
                    welcomed = true;
                    playOrderPrompt(OrderLookup.INTRO);
                }
            }));
        }
    }

    @Override
    public void dtmf(String digit) {
        if (orderLookup != null) {
            dispatch(() -> {
                if (!closed.get()) {
                    handleOrderResult("dtmf", orderLookup.key(digit));
                }
            });
        }
    }

    private void handleOrderResult(String method, OrderLookup.Result result) {
        if (result == null) {
            return;
        }
        welcomed = true;
        LOG.info("Order lookup sessionId={} method={} digits={} outcome={}",
                sessionId, method, result.digits(), result.outcome());
        playOrderPrompt(result.reply());
    }

    private void playOrderPrompt(String text) {
        syncGeneration();
        if (turn != null || output.hasQueuedModelAudio(generation)) {
            long advanced = output.interruptIfCurrent(generation, "order keypad submission");
            if (advanced == 0) {
                return;
            }
            requestGeneration(advanced);
            syncGeneration();
        }
        long now = System.nanoTime();
        turn = new ReplyTurn(service, this, output, sessionId, generation, now, now);
        turn.startPrompt(text);
    }

    @Override
    public boolean offerInput(long offeredGeneration, PcmPacket packet) {
        byte[] pcm = packet.pcm16le();
        if (packet.sampleRate() != RATE || pcm.length != PCM_FRAME) {
            return false;
        }
        boolean overflow;
        synchronized (inputLock) {
            if (closed.get() || status.state() == SpeechStatus.State.UNAVAILABLE
                    || offeredGeneration < minimumInputGeneration) {
                return false;
            }
            overflow = audio.size() == MAX_AUDIO_FRAMES;
            if (overflow) {
                audio.removeFirst();
            }
            audio.addLast(new InputFrame(offeredGeneration, pcm));
        }
        if (overflow) {
            service.count("asr_input_overflow");
        }
        return true;
    }

    @Override
    public void interrupt(long next) {
        requestGeneration(next);
        if (!closed.get()) {
            dispatch(this::syncGeneration);
        }
    }

    private void requestGeneration(long next) {
        synchronized (inputLock) {
            currentGeneration.accumulateAndGet(next, Math::max);
        }
    }

    @Override
    public SpeechStatus status() {
        return status;
    }

    @Override public boolean dispatch(Runnable action) {
        try {
            loop.execute(action);
            return true;
        } catch (RejectedExecutionException stopped) {
            return false;
        }
    }

    @Override public ScheduledFuture<?> after(long milliseconds, Runnable task) {
        return loop.schedule(task, milliseconds, TimeUnit.MILLISECONDS);
    }

    private void connect() {
        if (closed.get()) {
            return;
        }
        clearAudio();
        minimumAsrStart = 0;
        latestFinal = -1;
        var next = new Recognition();
        recognition = next;
        next.timeout = after(5000, next::fail);
        try {
            next.start();
        } catch (RuntimeException error) {
            next.fail();
        }
    }

    private void recognitionFailed(Recognition failed) {
        failed.stopTimers();
        if (recognition != failed || closed.get()) {
            return;
        }
        recognition = null;
        clearAudio();
        service.count("asr_disconnect");
        if (!connectedBefore || reconnects == MAX_RECONNECTS) {
            status = SpeechStatus.unavailable("streaming_asr_unavailable");
            stopTurn();
            LOG.info("Streaming ASR unavailable sessionId={}", sessionId);
        } else {
            status = SpeechStatus.degraded("streaming_asr_reconnecting");
            service.count("asr_reconnect");
            after(250L * ++reconnects, this::connect);
        }
    }

    private void syncGeneration() {
        boolean changed;
        synchronized (inputLock) {
            changed = applyPendingInputCut();
        }
        if (changed) {
            discardInputTurn();
        }
    }

    private void discardInputTurn() {
        if (recognition != null) {
            recognition.discardPendingSentences();
        }
        stopTurn();
    }

    // The session loop calls this with inputLock held. Playback-only changes already advanced generation.
    private boolean applyPendingInputCut() {
        long requested = currentGeneration.get();
        if (requested <= generation) {
            return false;
        }
        generation = requested;
        minimumInputGeneration = requested;
        if (recognition != null) {
            minimumAsrStart = recognition.sentMillis;
        }
        audio.removeIf(frame -> frame.generation() < requested);
        return true;
    }

    private void clearAudio() {
        synchronized (inputLock) {
            audio.clear();
        }
    }

    private void recognize(Recognition from, SpeechRecognizerResult result) {
        syncGeneration();
        if (closed.get() || from != recognition) {
            return;
        }
        Integer slice = result.getSliceType();
        if (slice == null || (slice != 0 && slice != 2) || result.getIndex() == null || result.getStartTime() == null) {
            return;
        }
        long index = result.getIndex();
        long start = result.getStartTime();
        String text = result.getVoiceTextStr() == null ? "" : result.getVoiceTextStr();
        if (start < minimumAsrStart || index <= latestFinal || from.recentSentenceEnds.contains(index)) {
            service.count("asr_stale_result");
            return;
        }
        if (orderLookup != null) {
            if (slice == 2) {
                latestFinal = index;
                if (welcomed && turn == null && !text.isBlank()) {
                    handleOrderResult("voice", orderLookup.spoken(text));
                }
            }
            return;
        }
        if (slice == 0) {
            if (index <= from.latestStarted) {
                return;
            }
            if (from.openSentences.size() == MAX_OPEN_SENTENCES) {
                service.count("asr_open_sentence_limit");
                from.fail();
                return;
            }
            long onset = from.audioNanos(start);
            service.elapsed("asr_onset", System.nanoTime() - onset);
            if ((turn != null || output.hasQueuedModelAudio(generation)) && !bargeIn(onset)) {
                return;
            }
            from.latestStarted = index;
            from.openSentences.add(index);
            return;
        }
        from.openSentences.remove(index);
        from.recentSentenceEnds.add(index);
        if (from.recentSentenceEnds.size() > RECENT_SENTENCE_ENDS) {
            var oldest = from.recentSentenceEnds.iterator();
            oldest.next();
            oldest.remove();
        }
        if (!text.isBlank() && (from.candidate == null || index > from.candidate.index())) {
            long recognizedAt = System.nanoTime();
            long onset = from.audioNanos(start);
            if (index > from.latestStarted) {
                from.latestStarted = index;
                service.elapsed("asr_onset", recognizedAt - onset);
            }
            long utteranceEnd = from.audioNanos(result.getEndTime() == null ? from.sentMillis : result.getEndTime());
            from.candidate = new RecognizedSentence(index, text, onset, recognizedAt, utteranceEnd);
        }
        replyToRecognizedSentence(from);
    }

    private void replyToRecognizedSentence(Recognition from) {
        RecognizedSentence candidate = from.candidate;
        if (candidate == null) {
            return;
        }
        // A newer onset may be noise. Hold the fallback without delaying a newer valid result.
        if (from.openSentences.higher(candidate.index()) != null) {
            if (from.sentenceEndTimeout == null) {
                from.sentenceEndTimeout = after(SENTENCE_END_TIMEOUT_MS, () -> {
                    syncGeneration();
                    if (from == recognition && from.candidate != null && !closed.get()) {
                        service.count("asr_sentence_end_timeout");
                        from.fail();
                    }
                });
            }
            return;
        }
        from.clearCandidate();
        from.openSentences.headSet(candidate.index(), true).clear();
        if ((turn != null || output.hasQueuedModelAudio(generation)) && !bargeIn(candidate.onset())) {
            return;
        }
        latestFinal = candidate.index();
        service.elapsed("asr_final", candidate.recognizedAt() - candidate.utteranceEnd());
        SpeechBackend.trace(output).measure("asr.final_estimated", generation, candidate.utteranceEnd(),
                candidate.recognizedAt(), true);
        output.transcript(generation, candidate.text());
        if (!closed.get() && currentGeneration.get() == generation) {
            turn = new ReplyTurn(service, this, output, sessionId, generation,
                    candidate.recognizedAt(), candidate.utteranceEnd());
            turn.start(candidate.text());
        }
    }

    private boolean bargeIn(long onset) {
        long advanced = output.interruptIfCurrent(generation, "caller speech");
        if (advanced == 0) {
            syncGeneration();
            return false;
        }
        generation = advanced;
        requestGeneration(advanced);
        service.count("barge_in");
        service.elapsed("barge_in_clear", System.nanoTime() - onset);
        if (turn != null) {
            turn.observeBargeIn(onset);
        }
        stopTurn();
        return true;
    }

    @Override public boolean isCurrent(ReplyTurn candidate, long offeredGeneration) {
        return !closed.get() && turn == candidate && currentGeneration.get() == offeredGeneration;
    }

    @Override public void replyFinished(ReplyTurn finished) {
        if (turn == finished) {
            turn = null;
            if (orderLookup != null) SpeechBackend.trace(output).mark("order.prompt_playout_complete", generation);
            if (recognition != null && recognition.ready) {
                status = SpeechStatus.READY;
            }
        }
    }

    @Override public void replyFailed(ReplyTurn failed, String reason) {
        if (!isCurrent(failed, generation)) {
            return;
        }
        stopTurn();
        status = SpeechStatus.degraded(reason);
        if (output.hasQueuedModelAudio(generation)) {
            long advanced = output.interruptIfCurrent(generation, "streaming reply failed");
            if (advanced != 0) {
                generation = advanced;
                requestGeneration(advanced);
            }
        }
        service.count(reason);
        LOG.info("Streaming reply failed sessionId={} turnId={} reason={}", sessionId, failed.id(), reason);
    }

    private void stopTurn() {
        ReplyTurn stopped = turn;
        turn = null;
        if (stopped != null) {
            stopped.cancel();
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            dispatch(() -> {
                try {
                    stopTurn();
                    clearAudio();
                    if (recognition != null) {
                        recognition.close();
                        recognition = null;
                    }
                } finally {
                    removed.accept(this);
                    loop.shutdown();
                }
            });
        }
    }

    private record InputFrame(long generation, byte[] pcm) {}

    private record RecognizedSentence(long index, String text, long onset, long recognizedAt, long utteranceEnd) {}

    private final class Recognition {
        final long connectingAt = System.nanoTime();
        final String voiceId = UUID.randomUUID().toString();
        final TencentSpeechClient.Listener listener = new TencentListener();
        ScheduledFuture<?> timeout;
        ScheduledFuture<?> ticker;
        ScheduledFuture<?> sentenceEndTimeout;
        Future<?> opening;
        volatile SpeechRecognizer sdk;
        volatile boolean acknowledged;
        long sentMillis;
        long streamStartNanos;
        long latestStarted = -1;
        final TreeSet<Long> openSentences = new TreeSet<>();
        final LinkedHashSet<Long> recentSentenceEnds = new LinkedHashSet<>();
        RecognizedSentence candidate;
        boolean ready;
        boolean stopped;

        void start() {
            listener.timing = SpeechBackend.trace(output);
            opening = service.openRecognition(() -> {
                try {
                    var settings = service.settings();
                    var request = new SpeechRecognizerRequest();
                    request.setVoiceId(voiceId);
                    request.setNonce(ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE));
                    request.setEngineModelType("8k_zh");
                    request.setVoiceFormat(1);
                    request.setNeedVad(1);
                    request.setFilterEmptyResult(0);
                    request.setVadSilenceTime(700);
                    sdk = new SpeechRecognizer(service.tencent(),
                            new Credential(settings.tencentAppId(), settings.tencentSecretId(), settings.tencentSecretKey()),
                            request, listener);
                    sdk.start(5000);
                    dispatch(this::initialized);
                } catch (Exception error) {
                    dispatch(this::fail);
                }
            });
        }

        void initialized() {
            if (stopped || closed.get() || recognition != this) {
                return;
            }
            if (!acknowledged) {
                fail();
                return;
            }
            ready = true;
            SpeechBackend.trace(output).elapsed("asr.client_ready", generation, connectingAt, true);
            connectedBefore = true;
            timeout.cancel(false);
            status = SpeechStatus.READY;
            ticker = loop.scheduleWithFixedDelay(this::tick, PACKET_MS, PACKET_MS, TimeUnit.MILLISECONDS);
        }

        private final class TencentListener extends TencentSpeechClient.Listener {
            @Override
            public void onRecognitionStart(SpeechRecognizerResponse response) {
                acknowledged = voiceId.equals(response.getVoiceId()) && response.getResult() == null;
            }

            @Override
            public void onSentenceBegin(SpeechRecognizerResponse response) {
                forward(response);
            }

            @Override
            public void onSentenceEnd(SpeechRecognizerResponse response) {
                forward(response);
            }

            private void forward(SpeechRecognizerResponse response) {
                if (voiceId.equals(response.getVoiceId())) {
                    dispatch(() -> recognize(Recognition.this, response.getResult()));
                }
            }

            @Override
            public void onRecognitionComplete(SpeechRecognizerResponse response) {
                dispatch(Recognition.this::fail);
            }

            @Override
            public void onFail(SpeechRecognizerResponse response) {
                dispatch(Recognition.this::fail);
            }

            @Override
            public void onClose(int code, String reason) {
                super.onClose(code, reason);
                dispatch(Recognition.this::fail);
            }

            @Override
            public void onRecognitionResultChange(SpeechRecognizerResponse response) {}

            @Override
            public void onMessage(SpeechRecognizerResponse response) {}
        }

        private void tick() {
            if (closed.get() || recognition != this) {
                return;
            }
            byte[] packet = new byte[FRAMES_PER_PACKET * PCM_FRAME];
            boolean changed;
            synchronized (inputLock) {
                changed = applyPendingInputCut();
                for (int i = 0; i < FRAMES_PER_PACKET; i++) {
                    InputFrame frame = audio.pollFirst();
                    if (frame == null) {
                        break;
                    }
                    System.arraycopy(frame.pcm(), 0, packet, i * PCM_FRAME, PCM_FRAME);
                }
                if (sentMillis == 0) {
                    streamStartNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(PACKET_MS);
                }
                sentMillis += PACKET_MS;
            }
            if (changed) {
                discardInputTurn();
            }
            try {
                sdk.write(packet);
            } catch (RuntimeException error) {
                service.count("asr_write_backpressure");
                fail();
            }
        }

        long audioNanos(long offsetMillis) {
            if (streamStartNanos == 0) {
                return System.nanoTime();
            }
            return streamStartNanos + TimeUnit.MILLISECONDS.toNanos(Math.max(0, Math.min(offsetMillis, sentMillis)));
        }

        void stopTimers() {
            discardPendingSentences();
            if (timeout != null) {
                timeout.cancel(false);
            }
            if (ticker != null) {
                ticker.cancel(false);
            }
        }

        void discardPendingSentences() {
            openSentences.clear();
            clearCandidate();
        }

        void clearCandidate() {
            candidate = null;
            if (sentenceEndTimeout != null) {
                sentenceEndTimeout.cancel(false);
                sentenceEndTimeout = null;
            }
        }

        void fail() {
            if (!stopped) {
                stopped = true;
                listener.connection.close();
                if (opening != null) {
                    opening.cancel(true);
                }
                recognitionFailed(this);
            }
        }

        void close() {
            if (stopped) {
                return;
            }
            stopped = true;
            stopTimers();
            if (ready) {
                try {
                    service.stopRecognition(() -> {
                        try {
                            sdk.stop(400);
                        } catch (Exception ignored) {
                            // A disconnected caller does not need a final transcript.
                        } finally {
                            listener.connection.close();
                        }
                    });
                    return;
                } catch (RejectedExecutionException overloaded) {
                    // Release the transport immediately if the SDK workers are occupied.
                }
            }
            listener.connection.close();
            if (opening != null) {
                opening.cancel(true);
            }
        }
    }
}
