package com.remond.speechgateway.provider.streaming;

import com.alibaba.nls.client.protocol.Constant;
import com.alibaba.nls.client.protocol.NlsClient;
import com.alibaba.nls.client.protocol.OutputFormatEnum;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizer;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizerListener;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizerResponse;
import com.alibaba.nls.client.transport.Connection;
import com.alibaba.nls.client.transport.ConnectionListener;
import com.remond.speechgateway.provider.SpeechBackend;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class ReplyTurn implements BusinessReply.Events {
    /** 回答只在所属通话的事件循环上推进；迟到回调必须同时匹配对象和代次。 */
    interface Owner {
        boolean dispatch(Runnable task);
        ScheduledFuture<?> after(long milliseconds, Runnable task);
        boolean isCurrent(ReplyTurn turn, long generation);
        void replyFinished(ReplyTurn turn);
        void replyFailed(ReplyTurn turn, String reason);
    }

    private static final int FRAME = StreamingResources.PCM_FRAME;
    private static final int PAUSE_READ_AT = 100;
    private static final int BUFFER_LIMIT = PAUSE_READ_AT + SdkConnection.MAX_BINARY / FRAME + 2;
    private static final int MEDIA_LOOKAHEAD = 3;
    private final StreamingResources service;
    private final Owner call;
    private final SpeechBackend.Output output;
    private final String sessionId;
    private final long generation;
    private final long recognizedAt;
    private final long utteranceEnd;
    private final String id = UUID.randomUUID().toString();
    private final BusinessReply business;
    private final ArrayDeque<byte[]> pcm = new ArrayDeque<>();
    private final StringBuilder pendingText = new StringBuilder();
    private final byte[] tail = new byte[FRAME];
    private final AtomicLong lastRtp = new AtomicLong();
    private final AtomicBoolean firstAudible = new AtomicBoolean();
    private final AtomicInteger inFlight = new AtomicInteger();
    private int tailSize;
    private Nls synthesis;
    private ScheduledFuture<?> deadline;
    private ScheduledFuture<?> inputDeadline;
    private ScheduledFuture<?> playout;
    private long lastOffer;
    private boolean businessDone;
    private boolean synthesisDone;
    private boolean audioReceived;
    private boolean textReceived;
    private boolean ended;

    ReplyTurn(StreamingResources service, Owner call, SpeechBackend.Output output, String sessionId,
            long generation, long recognizedAt, long utteranceEnd) {
        this.service = service;
        this.call = call;
        this.output = output;
        this.sessionId = sessionId;
        this.generation = generation;
        this.recognizedAt = recognizedAt;
        this.utteranceEnd = utteranceEnd;
        this.business = service.isOrderLookup() ? null
                : new BusinessReply(service.settings(), service.http(), service.json(), call::dispatch, id, this);
    }

    String id() {
        return id;
    }

    void start(String text) {
        service.replyOpened();
        deadline = call.after(45_000, () -> failed("streaming_turn_timeout"));
        inputDeadline = call.after(2000, () -> failed("reply_rpc_timeout"));
        business.start(sessionId, generation, text);
    }

    void startPrompt(String text) {
        service.replyOpened();
        deadline = call.after(45_000, () -> failed("streaming_turn_timeout"));
        delta(text);
        done();
    }

    @Override
    public void accepted() {
        if (active()) {
            record("reply_rpc_ack");
            activity();
        }
    }

    @Override
    public void activity() {
        if (active()) {
            cancelTask(inputDeadline);
            inputDeadline = call.after(5000, () -> failed("reply_stream_idle"));
        }
    }

    @Override
    public void delta(String text) {
        if (!active()) {
            return;
        }
        pendingText.append(text);
        if (!textReceived && !text.isBlank()) {
            textReceived = true;
            record("reply_first_text");
            if (business != null) {
                SpeechBackend.trace(output).elapsed("llm.cascade_first_text", generation, recognizedAt, true);
            }
        }
        advanceSynthesis();
    }

    private static boolean phraseBreak(int code) {
        return "。！？；!?;\n".indexOf(code) >= 0;
    }

    private int phraseEnd() {
        for (int index = 0; index < pendingText.length(); index++) {
            char character = pendingText.charAt(index);
            boolean period = character == '.' && index + 1 < pendingText.length()
                    && Character.isWhitespace(pendingText.charAt(index + 1));
            if (phraseBreak(character) || period) {
                int end = index + 1;
                while (end < pendingText.length() && "。！？；!?;.…」』”’".indexOf(pendingText.charAt(end)) >= 0) {
                    end++;
                }
                return end;
            }
        }
        return businessDone ? pendingText.length() : 0;
    }

    private void advanceSynthesis() {
        if (synthesisDone || synthesis != null || pcm.size() >= PAUSE_READ_AT) {
            return;
        }
        int end;
        while ((end = phraseEnd()) > 0) {
            String text = pendingText.substring(0, end).strip();
            pendingText.delete(0, end);
            if (text.codePoints().anyMatch(code -> !Character.isWhitespace(code)
                    && !phraseBreak(code) && ".…」』”’".indexOf(code) < 0)) {
                synthesis = new Nls();
                synthesis.open(text);
                return;
            }
        }
        if (businessDone) {
            synthesisDone = true;
            cancelTask(deadline);
        }
    }

    @Override
    public void done() {
        if (!active()) {
            return;
        }
        businessDone = true;
        cancelTask(inputDeadline);
        advanceSynthesis();
        if (synthesisDone) {
            startPlayout();
        }
    }

    @Override
    public void failed(String reason) {
        if (active()) {
            call.replyFailed(this, reason);
        }
    }

    private void receiveAudio(byte[] bytes) {
        if (!active() || bytes.length == 0) {
            return;
        }
        if (!audioReceived) {
            audioReceived = true;
            record("tts_first_audio");
        }
        int offset = 0;
        while (offset < bytes.length) {
            int take = Math.min(FRAME - tailSize, bytes.length - offset);
            System.arraycopy(bytes, offset, tail, tailSize, take);
            offset += take;
            tailSize += take;
            if (tailSize == FRAME) {
                if (pcm.size() >= BUFFER_LIMIT) {
                    failed("tts_audio_overflow");
                    return;
                }
                pcm.addLast(tail.clone());
                tailSize = 0;
            }
        }
        if (pcm.size() >= PAUSE_READ_AT) {
            service.count("tts_read_paused");
        }
        if (!pcm.isEmpty()) {
            startPlayout();
        }
    }

    private void synthesized() {
        if ((tailSize & 1) != 0 || !synthesis.sawAudio) {
            failed("tts_protocol");
            return;
        }
        if (tailSize > 0) {
            Arrays.fill(tail, tailSize, FRAME, (byte) 0);
            pcm.addLast(tail.clone());
            tailSize = 0;
        }
        synthesis.close();
        synthesis = null;
        advanceSynthesis();
        startPlayout();
    }

    private void startPlayout() {
        if (playout == null) {
            playout = call.after(0, this::play);
        }
    }

    private void play() {
        playout = null;
        if (!active()) {
            return;
        }
        long now = System.nanoTime();
        if (inFlight.get() != 0 && now - Math.max(lastOffer, lastRtp.get()) > TimeUnit.SECONDS.toNanos(5)) {
            failed("tts_playout_stalled");
            return;
        }
        // Media Core owns the playback clock. Give it a small lookahead to absorb scheduling jitter.
        while (!pcm.isEmpty() && inFlight.get() < MEDIA_LOOKAHEAD) {
            byte[] frame = pcm.removeFirst();
            boolean audible = containsVoice(frame);
            inFlight.incrementAndGet();
            if (!output.offerModelAudio(generation, frame, StreamingResources.RATE, () -> transmitted(audible))) {
                inFlight.decrementAndGet();
                service.count("tts_stale_frame");
                failed("tts_playout_rejected");
                return;
            }
            lastOffer = now;
        }
        if (synthesis == null) {
            advanceSynthesis();
        } else {
            synthesis.resumeAudio();
        }
        if (!pcm.isEmpty() || inFlight.get() != 0) {
            playout = call.after(20, this::play);
        } else if (synthesisDone) {
            finish();
        }
    }

    private void transmitted(boolean audible) {
        long now = System.nanoTime();
        lastRtp.set(now);
        service.frameTransmitted();
        if (audible && firstAudible.compareAndSet(false, true)) {
            service.elapsed("first_audible_rtp", now - utteranceEnd);
        }
        inFlight.decrementAndGet();
    }

    private static boolean containsVoice(byte[] frame) {
        for (int offset = 0; offset < frame.length; offset += 2) {
            short sample = (short) ((frame[offset] & 255) | frame[offset + 1] << 8);
            if (Math.abs((int) sample) >= 400) {
                return true;
            }
        }
        return false;
    }

    void observeBargeIn(long onset) {
        call.after(60, () -> {
            long last = lastRtp.get();
            if (last != 0) {
                service.elapsed("barge_in_last_rtp", last - onset);
            }
        });
    }

    private boolean active() {
        return !ended && call.isCurrent(this, generation);
    }

    private void record(String stage) {
        service.elapsed(stage, System.nanoTime() - recognizedAt);
    }

    private void finish() {
        dispose();
        service.count("reply_completed");
        call.replyFinished(this);
    }

    void cancel() {
        if (!ended) {
            dispose();
            if (business != null) {
                business.cancel();
            }
        }
    }

    private void dispose() {
        ended = true;
        service.replyClosed();
        cancelTask(deadline);
        cancelTask(inputDeadline);
        cancelTask(playout);
        pcm.clear();
        if (synthesis != null) {
            synthesis.close();
        }
    }

    private static void cancelTask(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private final class Nls {
        private final long requestedAt = System.nanoTime();
        private final Listener listener = new Listener();
        private final SdkConnection connection = new SdkConnection(true, listener::onOpen, this::receiveEvent,
                listener::onMessage, listener::onClose);
        private String taskId;
        private Future<?> operation;
        private ScheduledFuture<?> setup;
        private boolean sawAudio;
        private boolean audioPending;

        void open(String text) {
            setup = call.after(5000, () -> fail("tts_setup_timeout"));
            service.tokens().get().whenComplete((token, error) -> call.dispatch(() -> {
                if (!isCurrent()) {
                    return;
                }
                if (error != null) {
                    fail("tts_token_failed");
                    return;
                }
                try {
                    operation = service.openSynthesis(() -> start(token, text));
                } catch (RuntimeException busy) {
                    fail("tts_connect_failed");
                }
            }));
        }

        private void start(String token, String text) {
            try {
                var sdk = new SpeechSynthesizer(new TlsNlsClient(), token, listener);
                sdk.setAppKey(service.settings().aliyunAppKey());
                sdk.setVoice(service.settings().aliyunVoice());
                sdk.setFormat(OutputFormatEnum.PCM);
                sdk.setSampleRate(StreamingResources.RATE);
                sdk.setText(text);
                synchronized (listener) {
                    // The SDK initializes its completion latch just after sending StartSynthesis.
                    sdk.start();
                    taskId = sdk.getTaskId();
                }
                call.dispatch(() -> cancelTask(setup));
            } catch (Exception error) {
                call.dispatch(() -> fail("tts_socket_failed"));
            }
        }

        private void receiveEvent(String message) {
            synchronized (listener) {
                listener.onMessage(message);
            }
        }

        void resumeAudio() {
            if (isCurrent() && audioPending && pcm.size() < PAUSE_READ_AT) {
                audioPending = false;
                connection.resumeAudio();
            }
        }

        void close() {
            cancelTask(setup);
            connection.close();
            if (operation != null) {
                operation.cancel(true);
            }
        }

        private boolean isCurrent() {
            return synthesis == this && active();
        }

        private void fail(String reason) {
            if (isCurrent()) {
                SpeechBackend.trace(output).elapsed("tts.client_failed", generation, requestedAt, false);
                ReplyTurn.this.failed(reason);
            }
        }

        /** The SDK creates tasks and handles the protocol through this connection hook. */
        private final class TlsNlsClient extends NlsClient {
            @Override
            public Connection connect(String token, ConnectionListener events) throws Exception {
                var endpoint = service.settings().aliyunUrl();
                connection.connect(service.http(), endpoint,
                        SpeechBackend.trace(output).localHeaders(endpoint, Map.of(Constant.HEADER_TOKEN, token), generation));
                return connection;
            }
        }

        private final class Listener extends SpeechSynthesizerListener {
            @Override
            public void onMessage(ByteBuffer message) {
                byte[] bytes = new byte[message.remaining()];
                message.get(bytes);
                call.dispatch(() -> {
                    if (isCurrent()) {
                        if (!sawAudio && bytes.length != 0) {
                            SpeechBackend.trace(output).elapsed("tts.client_first_pcm", generation, requestedAt, true);
                            sawAudio = true;
                        }
                        audioPending = true;
                        receiveAudio(bytes);
                        resumeAudio();
                    }
                });
            }

            @Override
            public void onComplete(SpeechSynthesizerResponse response) {
                boolean valid = response.getStatus() == 20000000 && response.getTaskId() != null
                        && response.getTaskId().equals(taskId);
                call.dispatch(() -> {
                    if (isCurrent()) {
                        SpeechBackend.trace(output).elapsed("tts.client_sentence", generation, requestedAt, valid && sawAudio);
                        if (valid) {
                            synthesized();
                        } else {
                            fail("tts_protocol");
                        }
                    }
                });
            }

            @Override
            public void onFail(SpeechSynthesizerResponse response) {
                call.dispatch(() -> fail("tts_service_error"));
            }

            @Override
            public void onClose(int code, String reason) {
                super.onClose(code, reason);
                call.dispatch(() -> fail("tts_socket_failed"));
            }
        }
    }
}
