package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.remond.speechgateway.provider.openai.LunaOrderAgent.Message;
import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import com.remond.voice.trace.VoiceTrace;
import java.util.function.LongSupplier;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Correlates transcript fragments, asynchronous Agent work and playback with one Live session. */
final class LiveClientDialogue implements AutoCloseable {
    @FunctionalInterface
    interface Reply {
        String get(List<Message> context) throws Exception;
    }

    // 仅文字委派。由 Live 自己发声，后台结果不能直接进入已播历史。
    interface NativeReply {
        String request(String id, List<Message> context) throws Exception;
        void completed(String id, String text);
        void failed(String id, String reason);
    }

    @FunctionalInterface
    interface Synthesize {
        byte[] get(String sentence) throws Exception;
    }

    @FunctionalInterface
    interface TracedSynthesize {
        byte[] get(String text, VoiceTrace.Call timing, long generation) throws Exception;
    }

    record Workers(ThreadPoolExecutor business, ThreadPoolExecutor playback, Semaphore admissions) {}

    private static final Logger LOG = LoggerFactory.getLogger(LiveClientDialogue.class);
    private static final long SETTLE_MS = 300;
    private static final long MAX_SETTLE_MS = 1500;
    private static final long TRANSCRIPT_PAUSE_MS = 1250;
    private static final long MAX_TRANSCRIPT_LAG_MS = 2000;
    private static final int FRAME_BYTES = AlibabaPcmSpeech.RATE / 50 * 2;
    private static final int MAX_TEXT_CHARS = 300;
    private final String callId;
    private final LivePlayback playback;
    private final Reply agent;
    private final NativeReply nativeReply;
    private boolean awaitingSpoken;
    private final TracedSynthesize tts;
    private final VoiceTrace.Call timing;
    private final LongSupplier generation;
    private final Workers workers;
    private final ScheduledExecutorService clock;
    private final LiveProbeTrace probe;
    private final ArrayDeque<Message> history = new ArrayDeque<>();
    private final ArrayDeque<Fragment> fragments = new ArrayDeque<>();
    private final Set<String> delegatedIds = new HashSet<>();
    private String latestId;
    private long delegationOffset = -1;
    private long usedTranscriptEnd = -1;
    private Job current;
    private boolean closed;

    LiveClientDialogue(String callId, LivePlayback playback, Reply agent, Synthesize tts,
            Workers workers, ScheduledExecutorService clock, LiveProbeTrace probe) {
        this(callId, playback, agent, (text, ignored, gen) -> tts.get(text), workers, clock, probe,
                VoiceTrace.NOOP, () -> 0);
    }

    LiveClientDialogue(String callId, LivePlayback playback, Reply agent, TracedSynthesize tts,
            Workers workers, ScheduledExecutorService clock, LiveProbeTrace probe,
            VoiceTrace.Call timing, LongSupplier generation) {
        this.callId = callId;
        this.playback = playback;
        this.agent = agent;
        this.nativeReply = null;
        this.tts = tts;
        this.workers = workers;
        this.clock = clock;
        this.probe = probe;
        this.timing = timing;
        this.generation = generation;
    }

    LiveClientDialogue(String callId, NativeReply backend, Workers workers, ScheduledExecutorService clock) {
        this.callId = callId;
        this.nativeReply = java.util.Objects.requireNonNull(backend);
        this.workers = workers;
        this.clock = clock;
        this.timing = VoiceTrace.NOOP;
        this.generation = () -> 0;
        this.playback = null;
        this.agent = null;
        this.tts = null;
        this.probe = null;
    }

    synchronized void spoken(String text) {
        if (closed || nativeReply == null || current != null || text.isBlank()) return;
        // 委派的用户文本已经在 dispatch 入历史。等候实播时新到的片段属于下一问。
        if (!awaitingSpoken && !fragments.isEmpty()) {
            var sorted = fragments.stream().sorted(Comparator.comparingLong(Fragment::start)).toList();
            StringBuilder caller = new StringBuilder();
            for (var part : sorted) {
                caller.append(part.text());
                usedTranscriptEnd = Math.max(usedTranscriptEnd, part.end());
            }
            remember(new Message("user", caller.toString()));
            fragments.clear();
        }
        awaitingSpoken = false;
        remember(new Message("assistant", text));
    }

    synchronized void transcript(JsonNode event) {
        if (closed) {
            return;
        }
        long start = event.path("start_ms").asLong(-1);
        long end = event.path("end_ms").asLong(-1);
        String text = event.path("delta").asText();
        String id = event.path("event_id").asText();
        if (start < 0 || end < start || end <= usedTranscriptEnd || text.isBlank()
                || fragments.stream().anyMatch(part -> part.id().equals(id))) {
            return;
        }
        if (fragments.size() == 128) {
            fragments.removeFirst();
        }
        fragments.addLast(new Fragment(id, start, end,
                text.substring(0, Math.min(text.length(), 1024))));
        if (current != null && current.worker == null && current.includes(fragments.getLast())) {
            schedule(current);
        }
    }

    synchronized void delegated(JsonNode event) {
        JsonNode delegation = event.path("delegation");
        String id = delegation.path("id").asText();
        long offset = event.path("offset_ms").asLong(-1);
        if (closed || !"client".equals(delegation.path("target").asText()) || offset < 0
                || offset < delegationOffset || !id.matches("[A-Za-z0-9_-]{1,160}") || !delegatedIds.add(id)) {
            return;
        }
        LOG.info("Live client call {} delegated {} offsetMs {}", callId, id, offset);
        trace("delegated", id);
        awaitingSpoken = false;
        latestId = id;
        long floor = Math.max(delegationOffset, usedTranscriptEnd);
        delegationOffset = offset;
        fragments.removeIf(fragment -> fragment.start() < floor || fragment.end() <= floor);
        boolean replacing = current != null;
        if (replacing) {
            rememberDelivery(current, false);
            if (playback != null) playback.endAgent(current.id, "interrupted", current.sent.get());
            cancel(current);
        }
        current = new Job(id, floor, offset, replacing, generation.getAsLong());
        timing.mark("live.delegation", current.generation);
        schedule(current);
    }

    synchronized long interruptExternally(LongSupplier advanceGeneration) {
        // Acquire the dialogue lock before the media lock, as queue() does.
        // Keep the dialogue locked until the old job can no longer submit a frame.
        long generation = advanceGeneration.getAsLong();
        Job interrupted = current;
        current = null;
        latestId = null;
        awaitingSpoken = false;
        if (interrupted != null) {
            cancel(interrupted);
            rememberDelivery(interrupted, false);
            if (playback != null) playback.endAgent(interrupted.id, "externally_interrupted", interrupted.sent.get());
        }
        if (playback != null) playback.markExternalInterrupt(interrupted == null ? "" : interrupted.id);
        return generation;
    }

    synchronized List<Message> resetUpstream() {
        fragments.clear();
        delegatedIds.clear();
        delegationOffset = -1;
        awaitingSpoken = false;
        usedTranscriptEnd = -1;
        if (playback != null) playback.resetUpstream();
        // The business dialogue keeps its own history. Seed Live only with delivered speech and app guidance.
        return history.stream().filter(message -> !"user".equals(message.role())).toList();
    }

    private void schedule(Job job) {
        if (job.settle != null) {
            job.settle.cancel(false);
        }
        long remaining = Math.max(0, TimeUnit.NANOSECONDS.toMillis(job.deadline - System.nanoTime()));
        int revision = ++job.revision;
        job.settle = clock.schedule(() -> dispatch(job, revision), job.replacing ? remaining : Math.min(SETTLE_MS, remaining),
                TimeUnit.MILLISECONDS);
    }

    private synchronized void dispatch(Job job, int revision) {
        if (current != job || job.worker != null || job.revision != revision) {
            return;
        }
        var candidates = fragments.stream().filter(job::includes)
                .sorted(Comparator.comparingLong(Fragment::start).thenComparingLong(Fragment::end)).toList();
        List<Fragment> related = latestUtterance(candidates, job.offset);
        if (related.isEmpty()) {
            long remaining = job.deadline - System.nanoTime();
            if (remaining > TimeUnit.MILLISECONDS.toNanos(1)) {
                schedule(job);
            } else {
                current = null;
                trace("missing_transcript", job.id);
                if (nativeReply != null) nativeReply.failed(job.id, "missing_transcript");
                else speakWhenAvailable(job, "请简短请用户重说刚才的新业务要求。");
            }
            return;
        }
        var request = new StringBuilder();
        related.forEach(fragment -> request.append(fragment.text()));
        LOG.debug("Live client call {} job {} selected {} input segments from {} to {} ms ({} chars)",
                callId, job.id, related.size(), related.get(0).start(),
                related.get(related.size() - 1).end(), request.length());
        usedTranscriptEnd = related.stream().mapToLong(Fragment::end).max().orElse(usedTranscriptEnd);
        fragments.removeIf(job::includes);
        remember(new Message("user", request.toString()));
        List<Message> context = List.copyOf(history);
        if (!workers.admissions().tryAcquire()) {
            failed(job, "worker_busy");
            return;
        }
        job.admitted = true;
        submit(job, workers.business(), () -> run(job, context));
    }

    private void submit(Job job, ThreadPoolExecutor executor, Runnable action) {
        var task = new FutureTask<Void>(action, null);
        try {
            executor.execute(task);
            job.worker = task;
            job.executor = executor;
        } catch (RejectedExecutionException busy) {
            failed(job, "worker_busy");
        }
    }

    private static List<Fragment> latestUtterance(List<Fragment> parts, long offset) {
        if (parts.isEmpty() || parts.get(parts.size() - 1).end() < offset - MAX_TRANSCRIPT_LAG_MS) {
            return List.of();
        }
        int first = parts.size() - 1;
        while (first > 0 && parts.get(first).start() - parts.get(first - 1).end() <= TRANSCRIPT_PAUSE_MS) {
            first--;
        }
        return parts.subList(first, parts.size());
    }

    private void run(Job job, List<Message> context) {
        long started = System.nanoTime();
        try {
            String result = nativeReply == null ? agent.get(context) : nativeReply.request(job.id, context);
            if (result.isBlank() || result.length() > MAX_TEXT_CHARS) {
                throw new IOException("Invalid spoken reply length");
            }
            timing.elapsed("llm.live_client_reply", job.generation, started, true);
            synchronized (this) {
                if (current != job) {
                    return;
                }
                if (nativeReply != null) {
                    nativeReply.completed(job.id, result);
                    awaitingSpoken = true;
                    current = null;
                    releaseAdmission(job);
                    return;
                }
                LOG.info("Live client call {} Luna completed {}", callId, job.id);
            }
            synthesize(job, sentences(result), 0, CompletableFuture.completedFuture(null), "");
        } catch (InterruptedException cancelled) {
            timing.elapsed("llm.live_client_reply", job.generation, started, false);
            Thread.currentThread().interrupt();
            failed(job, "responses_InterruptedException");
        } catch (Exception error) {
            timing.elapsed("llm.live_client_reply", job.generation, started, false);
            failed(job, "responses_" + error.getClass().getSimpleName());
        }
    }

    private void synthesize(Job job, List<String> sentences, int index,
            CompletableFuture<Void> previous, String sentThrough) {
        try {
            String sentence = sentences.get(index);
            byte[] pcm = tts.get(sentence, timing, job.generation);
            // Keep at most one synthesized sentence ahead without occupying a worker during playback.
            await(job, previous, 22, () -> await(job, playback.awaitAvailable(), 3,
                    () -> submit(job, workers.playback(), () -> play(job, sentences, index, pcm, sentThrough + sentence))));
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            failed(job, "tts_InterruptedException");
        } catch (Exception error) {
            failed(job, "tts_" + error.getClass().getSimpleName());
        }
    }

    private void play(Job job, List<String> sentences, int index, byte[] pcm, String sentThrough) {
        try {
            CompletableFuture<Void> receipt = queue(job, pcm, sentThrough);
            if (index + 1 < sentences.size()) {
                synchronized (this) {
                    if (current == job) {
                        submit(job, workers.business(),
                                () -> synthesize(job, sentences, index + 1, receipt, sentThrough));
                    }
                }
            } else {
                await(job, receipt, 22, () -> complete(job));
            }
        } catch (Exception error) {
            failed(job, "tts_" + error.getClass().getSimpleName());
        }
    }

    private synchronized void await(Job job, CompletableFuture<Void> signal, int seconds, Runnable next) {
        if (current != job) {
            return;
        }
        CompletableFuture<Void> waiting = signal.copy();
        job.waiting = waiting;
        if (!waiting.isDone()) {
            job.waitDeadline = clock.schedule(() -> waiting.completeExceptionally(new TimeoutException()),
                    seconds, TimeUnit.SECONDS);
        }
        waiting.whenCompleteAsync((ignored, error) -> resume(job, waiting, error, next), clock);
    }

    private synchronized void resume(Job job, CompletableFuture<Void> waiting, Throwable error, Runnable next) {
        if (current != job || job.waiting != waiting) {
            return;
        }
        job.waiting = null;
        if (job.waitDeadline != null) {
            job.waitDeadline.cancel(false);
            job.waitDeadline = null;
        }
        if (error != null) {
            failed(job, "tts_" + error.getClass().getSimpleName());
        } else {
            try {
                next.run();
            } catch (RuntimeException failed) {
                failed(job, "tts_" + failed.getClass().getSimpleName());
            }
        }
    }

    private void complete(Job job) {
        try {
            rememberDelivery(job, true);
            playback.endAgent(job.id, "completed", job.sent.get());
            trace("completed", job.id);
        } finally {
            current = null;
            releaseAdmission(job);
        }
    }

    private static List<String> sentences(String text) {
        List<String> result = new ArrayList<>();
        for (String part : text.split("(?<=[。！？；])|\\R+")) {
            String sentence = part.strip();
            if (!sentence.isEmpty()) {
                result.add(sentence);
            }
        }
        return result;
    }

    private CompletableFuture<Void> queue(Job job, byte[] pcm, String sentThrough) throws IOException {
        if (pcm.length == 0 || (pcm.length % 2) != 0) {
            throw new IOException("Empty or malformed TTS PCM");
        }
        var receipt = new CompletableFuture<Void>();
        for (int offset = 0; offset < pcm.length; offset += FRAME_BYTES) {
            int end = offset + FRAME_BYTES;
            byte[] frame = Arrays.copyOfRange(pcm, offset, end);
            boolean first = offset == 0 && !job.firstRtp.get();
            boolean last = end >= pcm.length;
            Runnable sent = first || last ? () -> {
                if (first && job.firstRtp.compareAndSet(false, true)) {
                    trace("audio_sent", job.id);
                }
                if (last) {
                    job.sent.set(sentThrough);
                    receipt.complete(null);
                }
            } : null;
            synchronized (this) {
                if (current != job || !playback.agentFrame(job.id, frame, sent)) {
                    throw new IOException("Agent playback stopped");
                }
            }
        }
        return receipt;
    }

    private synchronized void failed(Job job, String reason) {
        if (current != job) {
            return;
        }
        LOG.warn("Live client call {} job {} failed {}", callId, job.id, reason);
        trace("failed", job.id);
        try {
            rememberDelivery(job, false);
            if (nativeReply != null) nativeReply.failed(job.id, reason);
            else playback.endAgent(job.id, "failed", job.sent.get());
        } finally {
            current = null;
            releaseAdmission(job);
        }
        if (nativeReply == null) speakWhenAvailable(job, "请用一句话告诉用户，本次语音回复暂时无法完成，请对方重试。");
    }

    private void speakWhenAvailable(Job job, String guidance) {
        playback.awaitAvailable().thenRunAsync(() -> speakIfLatest(job, guidance), clock);
    }

    private synchronized void speakIfLatest(Job job, String guidance) {
        if (!closed && current == null && job.id.equals(latestId)) {
            playback.say(job.id, guidance);
        }
    }

    private void trace(String kind, String id) {
        if (probe != null) {
            probe.add(kind, id);
        }
    }

    private void rememberDelivery(Job job, boolean completed) {
        if (nativeReply != null || job.worker == null) {
            return;
        }
        String sent = job.sent.get();
        if (!sent.isBlank()) {
            remember(new Message("assistant", sent));
        }
        if (!completed) {
            remember(new Message("developer", "上一轮播报已结束。仅把上面已完整播出的确认当作业务状态，"
                    + "上一轮用户提到但尚未确认的改动未生效。"));
        }
    }

    private void remember(Message message) {
        if (history.size() == 20) {
            history.removeFirst();
        }
        history.addLast(message);
    }

    private void releaseAdmission(Job job) {
        if (job.admitted) {
            job.admitted = false;
            workers.admissions().release();
        }
    }

    private void cancel(Job job) {
        job.cancel();
        releaseAdmission(job);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (current != null) {
            cancel(current);
            current = null;
        }
        if (playback != null) playback.close();
        history.clear();
        fragments.clear();
        delegatedIds.clear();
        LOG.info("Live client call {} tasks and playback closed", callId);
    }

    private record Fragment(String id, long start, long end, String text) {}

    private static final class Job {
        private final String id;
        private final long floor;
        private final long generation;
        private final long offset;
        private final boolean replacing;
        private final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_SETTLE_MS);
        private final AtomicBoolean firstRtp = new AtomicBoolean();
        private final AtomicReference<String> sent = new AtomicReference<>("");
        private Future<?> settle;
        private Future<?> waitDeadline;
        private CompletableFuture<Void> waiting;
        private boolean admitted;
        private int revision;
        private FutureTask<Void> worker;
        private ThreadPoolExecutor executor;

        private Job(String id, long floor, long offset, boolean replacing, long generation) {
            this.id = id;
            this.floor = floor;
            this.generation = generation;
            this.offset = offset;
            this.replacing = replacing;
        }

        private boolean includes(Fragment fragment) {
            return fragment.start() >= floor && fragment.end() > floor
                    && (fragment.start() <= offset || fragment.start() - offset <= MAX_SETTLE_MS);
        }

        private void cancel() {
            if (settle != null) {
                settle.cancel(false);
            }
            if (worker != null) {
                worker.cancel(true);
                executor.remove(worker);
            }
            if (waitDeadline != null) {
                waitDeadline.cancel(false);
                waitDeadline = null;
            }
            if (waiting != null) {
                waiting.cancel(false);
                waiting = null;
            }
        }
    }
}
