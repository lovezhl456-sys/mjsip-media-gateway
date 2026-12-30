package com.remond.speechgateway.provider.moss;

import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Tracks the contiguous RTP prefix sent for each reply. Only the call loop mutates playback state. */
final class MossPlayback {
    static final int RATE = 16_000;
    static final int FRAME_BYTES = 640;
    static final int MAX_PCM_BYTES = 500 * FRAME_BYTES;
    private static final int MAX_IN_FLIGHT = 5;
    private static final int MAX_REPLIES = 32;
    private static final int RECENT_REPLIES = 128;
    private static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long STOP_DRAIN_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final SpeechBackend.Output output;
    private final Consumer<Receipt> receipts;
    private final MeterRegistry metrics;
    private final DistributionSummary backlog;
    private final Map<Reply, Run> runs = new LinkedHashMap<>();
    private final Map<Reply, Boolean> recent = new LinkedHashMap<>();
    private Context pending;
    private long generation = 1;

    private final boolean cumulativeStop;

    MossPlayback(SpeechBackend.Output output, Consumer<Receipt> receipts, MeterRegistry metrics,
            boolean cumulativeStop) {
        this.cumulativeStop = cumulativeStop;
        this.output = output;
        this.receipts = receipts;
        this.metrics = metrics;
        backlog = metrics.summary("speech.gateway.moss.playout_backlog.ms");
    }

    long generation() {
        return generation;
    }

    void started(Reply reply) {
        if (!recent.containsKey(reply) && !runs.containsKey(reply)) {
            require(runs.size() < MAX_REPLIES, "moss_playback_overflow");
            runs.put(reply, new Run());
        }
    }

    void context(Reply reply, String chunk) {
        require(pending == null, "moss_audio_context_overlap");
        started(reply);
        pending = new Context(reply, chunk);
    }

    void audio(byte[] pcm, long now) {
        require(pending != null && (pcm.length & 1) == 0, "moss_invalid_audio");
        Context context = pending;
        pending = null;
        Run run = runs.get(context.reply());
        if (run == null || run.stopping) {
            return;
        }
        require(!run.done, "moss_audio_after_done");
        long buffered = runs.values().stream().mapToLong(reply -> reply.received - reply.sent).sum();
        require(buffered + pcm.length <= MAX_PCM_BYTES && run.chunks.size() < 4096, "moss_playback_overflow");
        backlog.record((buffered + pcm.length) / 32.0);
        run.append(context.chunk(), pcm);
        pump(now);
    }

    void done(Reply reply, long now) {
        if (!recent.containsKey(reply)) {
            started(reply);
            Run run = runs.get(reply);
            if (!run.stopping && !run.done) {
                run.done = true;
                if (run.partialBytes != 0) {
                    run.queue.addLast(new Frame(run.partial, run.received));
                    run.partial = null;
                    run.partialBytes = 0;
                }
            }
            pump(now);
        }
    }

    void stop(Reply reply, boolean terminal, long now) {
        if (recent.containsKey(reply)) {
            if (terminal) {
                recent.put(reply, false);
            }
            return;
        }
        Run run = runs.get(reply);
        if (run == null) {
            receipts.accept(Receipt.stopped(reply, 0));
            finish(reply, !terminal);
            return;
        }
        if (terminal) {
            run.interrupted = true;
        }
        if (run.stopping) {
            return;
        }
        // A queued reply has sent no audio and can stop without affecting the current generation.
        if (!head().getKey().equals(reply)) {
            stopReceipt(reply, run);
            finish(reply, !run.interrupted);
            return;
        }
        run.stopping = true;
        run.stopAt = now;
        if (run.offered) {
            advance("moss_audio_stop");
        }
        pump(now);
    }

    void endedWithoutCompletion(Reply reply, long now) {
        if (runs.containsKey(reply)) {
            stop(reply, true, now);
        } else if (!recent.containsKey(reply)) {
            finish(reply, false);
        }
    }

    void interrupted(Reply reply, long now) {
        if (reply == null && runs.size() == 1 && !recent.containsValue(true)) {
            reply = head().getKey();
        }
        if (reply != null) {
            stop(reply, true, now);
        } else if (runs.isEmpty()) {
            // An unkeyed terminal event can settle the only outstanding stop.
            var awaiting = recent.entrySet().stream().filter(Map.Entry::getValue).toList();
            if (awaiting.size() == 1) {
                awaiting.get(0).setValue(false);
            }
        }
    }

    void pump(long now) {
        while (!runs.isEmpty()) {
            var entry = head();
            Reply reply = entry.getKey();
            Run run = entry.getValue();
            confirm(reply, run);
            if (run.stopping) {
                if (!run.inFlight.isEmpty() && now - run.stopAt < STOP_DRAIN_NANOS) {
                    return;
                }
                stopReceipt(reply, run);
                if (run.offered) {
                    metrics.timer("speech.gateway.moss.latency", "stage", "stop_to_last_rtp")
                            .record(Math.max(0, run.lastProgress - run.stopAt), TimeUnit.NANOSECONDS);
                }
                finish(reply, !run.interrupted);
                continue;
            }
            if (!run.inFlight.isEmpty()) {
                require(now - run.lastProgress < STALL_NANOS, "moss_playback_stalled");
            }
            if (run.done && run.sent == run.received) {
                receipts.accept(Receipt.complete(reply));
                finish(reply, false);
                continue;
            }
            offer(run, now);
            return;
        }
    }

    private void offer(Run run, long now) {
        while (!run.queue.isEmpty() && run.inFlight.size() < MAX_IN_FLIGHT) {
            Frame frame = run.queue.removeFirst();
            if (run.inFlight.isEmpty()) {
                run.lastProgress = now;
            }
            require(output.offerModelAudio(generation, frame.pcm, RATE, frame::transmitted), "moss_playback_rejected");
            run.offered = true;
            run.inFlight.addLast(frame);
        }
    }

    private void confirm(Reply reply, Run run) {
        while (!run.inFlight.isEmpty() && run.inFlight.peekFirst().sentAt != 0) {
            Frame frame = run.inFlight.removeFirst();
            if (run.sent == 0) {
                metrics.timer("speech.gateway.moss.latency", "stage", "first_reply_rtp")
                        .record(Math.max(0, frame.sentAt - run.firstAudioAt), TimeUnit.NANOSECONDS);
            }
            run.sent = frame.end;
            run.lastProgress = frame.sentAt;
        }
        while (!run.chunks.isEmpty() && run.chunks.peekFirst().end() <= run.sent) {
            receipts.accept(Receipt.chunk(reply, run.chunks.removeFirst().id()));
        }
    }

    private void stopReceipt(Reply reply, Run run) {
        long start = cumulativeStop ? 0 : run.chunks.isEmpty() ? run.received : run.chunks.peekFirst().start();
        receipts.accept(Receipt.stopped(reply, Math.max(0, run.sent - start) / 32.0));
    }

    void discard() {
        if (!runs.isEmpty()) {
            Run active = head().getValue();
            if (active.offered && !active.stopping) {
                advance("moss_media_closed");
            }
        }
        runs.clear();
        recent.clear();
        pending = null;
    }

    private void advance(String reason) {
        long next = output.interruptIfCurrent(generation, reason);
        if (next != 0) {
            generation = next;
        }
    }

    private Map.Entry<Reply, Run> head() {
        return runs.entrySet().iterator().next();
    }

    private void finish(Reply reply, boolean awaitingInterrupted) {
        runs.remove(reply);
        if (recent.size() == RECENT_REPLIES) {
            recent.remove(recent.keySet().iterator().next());
        }
        recent.put(reply, awaitingInterrupted);
    }

    static void require(boolean valid, String reason) {
        if (!valid) {
            throw new Failure(reason);
        }
    }

    record Reply(String runId, String turnId) {}

    record Receipt(String action, Reply reply, String chunk, Double playedMs) {
        static Receipt chunk(Reply reply, String chunk) {
            return new Receipt("playback.chunk.completed", reply, chunk, null);
        }

        static Receipt complete(Reply reply) {
            return new Receipt("playback.completed", reply, null, null);
        }

        static Receipt stopped(Reply reply, double playedMs) {
            return new Receipt("playback.stopped", reply, null, playedMs);
        }
    }

    static final class Failure extends RuntimeException {
        Failure(String reason) {
            super(reason);
        }
    }

    private record Context(Reply reply, String chunk) {}
    private record Chunk(String id, long start, long end) {}

    private static final class Frame {
        final byte[] pcm;
        final long end;
        volatile long sentAt;

        Frame(byte[] pcm, long end) {
            this.pcm = pcm;
            this.end = end;
        }

        void transmitted() {
            sentAt = System.nanoTime();
        }
    }

    private static final class Run {
        final ArrayDeque<Chunk> chunks = new ArrayDeque<>();
        final ArrayDeque<Frame> queue = new ArrayDeque<>();
        final ArrayDeque<Frame> inFlight = new ArrayDeque<>();
        byte[] partial = new byte[FRAME_BYTES];
        int partialBytes;
        long received;
        long assembled;
        long sent;
        long firstAudioAt;
        long lastProgress;
        long stopAt;
        boolean offered;
        boolean done;
        boolean stopping;
        boolean interrupted;

        void append(String chunk, byte[] pcm) {
            chunks.addLast(new Chunk(chunk, received, received + pcm.length));
            if (pcm.length != 0 && received == 0) {
                firstAudioAt = System.nanoTime();
            }
            received += pcm.length;
            for (int offset = 0; offset < pcm.length;) {
                int length = Math.min(pcm.length - offset, FRAME_BYTES - partialBytes);
                System.arraycopy(pcm, offset, partial, partialBytes, length);
                offset += length;
                partialBytes += length;
                if (partialBytes == FRAME_BYTES) {
                    assembled += FRAME_BYTES;
                    queue.addLast(new Frame(partial, assembled));
                    partial = new byte[FRAME_BYTES];
                    partialBytes = 0;
                }
            }
        }
    }
}
