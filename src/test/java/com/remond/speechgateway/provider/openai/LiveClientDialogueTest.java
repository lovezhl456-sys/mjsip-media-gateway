package com.remond.speechgateway.provider.openai;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LiveClientDialogueTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final AtomicLong generation = new AtomicLong(1);
    private final LinkedBlockingQueue<Update> notifications = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Runnable> agentReceipts = new LinkedBlockingQueue<>();
    private final LivePlayback playback = new LivePlayback("test", new Output(), generation::get, timer,
            (type, event, id, content) -> notifications.add(new Update(type, event, id, content)));

    @AfterEach
    void shutdown() {
        playback.close();
        workers.shutdownNow();
        timer.shutdownNow();
    }

    @Test
    void waitsForTrailingTranscriptAndReleasesDownlinkEvenWithoutAcknowledgement() throws Exception {
        var pending = new LinkedBlockingQueue<Runnable>();
        var settleTimer = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                if (unit.toMillis(delay) != 300) {
                    return super.schedule(task, delay, unit);
                }
                pending.add(task);
                // Keep the actual executor from racing the two transcript revisions in this test.
                return super.schedule(task, 1, TimeUnit.DAYS);
            }
        };
        try (var dialogue = new LiveClientDialogue("test", playback, context -> {
            assertEquals("请改到星期日", context.get(0).content());
            return "已改到星期日。";
        }, sentence -> new byte[320], new LiveClientDialogue.Workers(workers, workers, new Semaphore(40)),
                settleTimer, null)) {
            transcript(dialogue, 80, 120, "请改到");
            delegate(dialogue, "round-1", 100);
            Runnable firstRevision = pending.remove();
            transcript(dialogue, 120, 280, "星期日");
            Runnable latestRevision = pending.remove();
            firstRevision.run();
            assertEquals(0, workers.getTaskCount());
            assertTrue(notifications.isEmpty());
            latestRevision.run();
            Update start = update();
            assertTrue(start.content().contains("现在直接"));
            assertFalse(playback.liveAvailable());
            agentReceipts.poll(1, TimeUnit.SECONDS).run();
            Update complete = update();
            assertTrue(complete.content().contains("已改到星期日"));
            playback.acknowledged(start.event());
            assertFalse(playback.liveAvailable());
            playback.awaitAvailable().get(3, TimeUnit.SECONDS);
            assertTrue(playback.liveAvailable());
        } finally {
            settleTimer.shutdownNow();
        }
    }

    @Test
    void noNewTranscriptOrProviderFailureRestoresLiveReply() throws Exception {
        try (var dialogue = dialogue(context -> {
            if (context.get(context.size() - 1).content().equals("Luna失败")) {
                throw new IOException();
            }
            return "测试。";
        }, sentence -> {
            throw new IOException();
        })) {
            delegate(dialogue, "missing", 0);
            assertTrue(update().content().contains("重说"));
            transcript(dialogue, 1, 100, "Luna失败");
            delegate(dialogue, "luna", 100);
            assertEquals("session.commentary.append", update().type());
            transcript(dialogue, 100, 200, "TTS失败");
            delegate(dialogue, "tts", 200);
            assertEquals("session.commentary.append", update().type());
            assertTrue(playback.liveAvailable());
            assertTrue(agentReceipts.isEmpty());
        }
    }

    @Test
    void externalCutOfDirectLiveAudioPublishesTheLatestAudioBoundaryWithoutADelegatedJob() {
        var trace = new LiveProbeTrace();
        var pcmFrames = new ArrayList<byte[]>();
        var cueReceipts = new ArrayList<Runnable>();
        var output = new SpeechBackend.Output() {
            @Override public void play(long id, byte[] pcm, int rate) {
                assertEquals(generation.get(), id);
                pcmFrames.add(pcm);
            }

            @Override public boolean offerPlaybackCue(long id, byte[] pcm, int rate, Runnable receipt) {
                assertEquals(generation.get(), id);
                pcmFrames.add(pcm);
                cueReceipts.add(receipt);
                return true;
            }

            @Override public void transcript(long id, String text) {}
            @Override public long interrupt(String reason) {
                return generation.incrementAndGet();
            }
        };
        var playout = new LivePlayback("probe", output, generation::get, timer,
                (type, event, id, content) -> notifications.add(new Update(type, event, id, content)), trace);
        var workerSet = new LiveClientDialogue.Workers(workers, workers, new Semaphore(40));
        try (var dialogue = new LiveClientDialogue("probe", playout, context -> "", text -> new byte[0],
                workerSet, timer, trace)) {
            assertEquals(2, dialogue.interruptExternally(generation::incrementAndGet));
            assertEquals(3, dialogue.interruptExternally(generation::incrementAndGet));
            var events = trace.snapshot();
            assertEquals(2, events.size());
            assertEquals("interrupted", events.get(0).kind());
            assertEquals("interrupted", events.get(1).kind());
            assertEquals("", events.get(1).delegationId());
            assertTrue(pcmFrames.isEmpty());

            byte[] speech = {1, 2, 3, 4};
            playout.liveFrame(3, speech, 24000);
            assertEquals(BrowserPlaybackCue.FRAMES + 1, pcmFrames.size());
            int cue = (int) (events.get(1).sequence() % BrowserPlaybackCue.BANK_SIZE);
            assertEquals(BrowserPlaybackCue.FRAMES, cueReceipts.size());
            assertNotNull(cueReceipts.get(BrowserPlaybackCue.FRAMES - 1));
            for (int index = 0; index < BrowserPlaybackCue.FRAMES; index++) {
                assertArrayEquals(BrowserPlaybackCue.frame(cue, index), pcmFrames.get(index));
            }
            assertArrayEquals(speech, pcmFrames.get(pcmFrames.size() - 1));
            playout.liveFrame(3, speech, 24000);
            assertEquals(BrowserPlaybackCue.FRAMES + 2, pcmFrames.size());
        }
    }

    @Test
    void ignoresACompletedSynthesisFromAnObsoleteJob() throws Exception {
        var inOldTts = new CountDownLatch(1);
        var deliverOldTts = new CountDownLatch(1);
        try (var dialogue = dialogue(context -> context.get(context.size() - 1).content() + "。", sentence -> {
            if (sentence.equals("旧。")) {
                inOldTts.countDown();
                try {
                    deliverOldTts.await();
                } catch (InterruptedException ignored) {
                    // Simulate a provider returning bytes in spite of cancellation.
                }
            }
            return new byte[320];
        })) {
            transcript(dialogue, 0, 10, "旧");
            delegate(dialogue, "old", 10);
            assertTrue(inOldTts.await(2, TimeUnit.SECONDS));
            transcript(dialogue, 10, 20, "新");
            delegate(dialogue, "new", 20);
            deliverOldTts.countDown();
            Update start = update();
            assertEquals("new", start.id());
            agentReceipts.poll(1, TimeUnit.SECONDS).run();
            assertTrue(update().content().contains("新。"));
        } finally {
            deliverOldTts.countDown();
        }
    }

    @Test
    void externalInterruptInvalidatesPendingTtsAndAllowsTheNextDelegation() throws Exception {
        var enteredTts = new CountDownLatch(1);
        var releaseTts = new CountDownLatch(1);
        try (var dialogue = dialogue(context -> context.get(context.size() - 1).content() + "。", sentence -> {
            if (sentence.equals("旧。")) {
                enteredTts.countDown();
                try {
                    assertTrue(releaseTts.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException ignored) {
                    // The supplier can still return audio after cancellation.
                }
            }
            return new byte[320];
        })) {
            transcript(dialogue, 0, 10, "旧");
            delegate(dialogue, "old", 10);
            assertTrue(enteredTts.await(2, TimeUnit.SECONDS));
            assertEquals(2, dialogue.interruptExternally(generation::incrementAndGet));
            releaseTts.countDown();
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getActiveCount() == 0);
            assertEquals(2, generation.get());
            assertTrue(notifications.isEmpty());
            assertTrue(agentReceipts.isEmpty());

            transcript(dialogue, 20, 30, "新");
            delegate(dialogue, "new", 30);
            assertEquals("new", update().id());
            agentReceipts.poll(1, TimeUnit.SECONDS).run();
            assertTrue(update().content().contains("新。"));
        } finally {
            releaseTts.countDown();
        }
    }

    @Test
    void ninthDelegateStartsWhileEightOthersWaitForRtpReceipts() throws Exception {
        var business = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(40));
        var sender = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(40));
        var shared = new LiveClientDialogue.Workers(business, sender, new Semaphore(40));
        var calls = new ArrayList<LiveClientDialogue>();
        var reachedPlayback = new CountDownLatch(8);
        var ninthModel = new CountDownLatch(1);
        try {
            for (int index = 0; index < 9; index++) {
                boolean ninth = index == 8;
                var callGeneration = new AtomicLong(1);
                var output = new SpeechBackend.Output() {
                    @Override public void play(long generation, byte[] pcm, int rate) {}
                    @Override public void transcript(long generation, String text) {}
                    @Override public long interrupt(String reason) { return callGeneration.incrementAndGet(); }
                    @Override public boolean offerModelAudio(long generation, byte[] pcm, int rate, Runnable sent) {
                        if (!ninth) {
                            reachedPlayback.countDown();
                        }
                        return true;
                    }
                };
                String id = "simultaneous-" + index;
                var lane = new LivePlayback(id, output, callGeneration::get, timer, (type, event, job, content) -> {});
                var call = new LiveClientDialogue(id, lane, context -> {
                    if (ninth) {
                        ninthModel.countDown();
                    }
                    return "回复。";
                }, sentence -> new byte[320], shared, timer, null);
                calls.add(call);
                if (ninth) {
                    assertTrue(reachedPlayback.await(2, TimeUnit.SECONDS));
                }
                transcript(call, 0, 100, "查询");
                delegate(call, id, 100);
            }
            assertTrue(ninthModel.await(2, TimeUnit.SECONDS));
            assertEquals(31, shared.admissions().availablePermits());
        } finally {
            calls.forEach(LiveClientDialogue::close);
            business.shutdownNow();
            sender.shutdownNow();
        }
        assertEquals(40, shared.admissions().availablePermits());
    }

    @Test
    void readySecondSentenceDoesNotWaitBehindBusinessCalls() throws Exception {
        var sender = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        var shared = new LiveClientDialogue.Workers(workers, sender, new Semaphore(3));
        var prepared = new CountDownLatch(1);
        try (var dialogue = new LiveClientDialogue("test", playback, context -> "第一句。第二句。", sentence -> {
            if ("第二句。".equals(sentence)) {
                prepared.countDown();
            }
            return new byte[320];
        }, shared, timer, null)) {
            transcript(dialogue, 0, 100, "查询");
            delegate(dialogue, "two-sentences", 100);
            Runnable first = agentReceipts.poll(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertTrue(prepared.await(2, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getActiveCount() == 0);
            var release = occupyWorkers();
            try {
                first.run();
                Runnable second = agentReceipts.poll(1, TimeUnit.SECONDS);
                assertNotNull(second);
                second.run();
                assertTrue(update().content().contains("现在直接"));
                assertTrue(update().content().contains("第一句。第二句。"));
            } finally {
                release.countDown();
            }
        } finally {
            sender.shutdownNow();
        }
    }

    @Test
    void externalInterruptReleasesAWorkerWaitingForPlaybackReceipt() throws Exception {
        try (var dialogue = dialogue(context -> context.get(context.size() - 1).content() + "。", sentence -> new byte[320])) {
            transcript(dialogue, 0, 10, "旧");
            delegate(dialogue, "old", 10);
            assertEquals("old", update().id());
            assertEquals(2, generation.get());
            assertNotNull(agentReceipts.poll(1, TimeUnit.SECONDS));

            assertThrows(IllegalArgumentException.class, () -> dialogue.interruptExternally(() -> {
                throw new IllegalArgumentException("invalid generation");
            }));
            assertFalse(playback.liveAvailable());
            assertEquals(2, generation.get());
            assertTrue(notifications.isEmpty());

            assertEquals(3, dialogue.interruptExternally(generation::incrementAndGet));
            Update interrupted = update();
            assertEquals("old", interrupted.id());
            assertTrue(interrupted.content().contains("已经打断"));
            assertFalse(interrupted.content().contains("已完整送出的话"));
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getActiveCount() == 0);
            assertEquals(3, generation.get());
            playback.acknowledged(interrupted.event());
            assertTrue(playback.liveAvailable());

            transcript(dialogue, 20, 30, "新");
            delegate(dialogue, "new", 30);
            assertEquals("new", update().id());
            agentReceipts.poll(1, TimeUnit.SECONDS).run();
            assertTrue(update().content().contains("新。"));
        }
    }

    @Test
    void delayedOldSpeechAloneDoesNotStartTheNewAgent() throws Exception {
        var calls = new LinkedBlockingQueue<>();
        try (var dialogue = dialogue(context -> {
            calls.add(context);
            return "旧结果。";
        }, sentence -> new byte[320])) {
            transcript(dialogue, 100, 400, "把订单改到周五");
            delegate(dialogue, "first", 1000);
            assertEquals("first", update().id());
            transcript(dialogue, 450, 700, "下午三点");
            delegate(dialogue, "second", 3500);
            Update interrupted = update();
            playback.acknowledged(interrupted.event());
            Update clarify = update();
            assertEquals("second", clarify.id());
            assertTrue(clarify.content().contains("重说"));
            assertEquals(1, calls.size());
        }
    }

    @Test
    void excludesTheEarlierFillerAndWaitsForTheNewDateDuringAnInterruption() throws Exception {
        var requests = new LinkedBlockingQueue<String>();
        try (var dialogue = dialogue(context -> {
            String latest = context.get(context.size() - 1).content();
            requests.add(latest);
            return "处理结果。";
        }, sentence -> new byte[320])) {
            transcript(dialogue, 80, 200, "读商品清单");
            delegate(dialogue, "list", 300);
            assertEquals("读商品清单", requests.poll(2, TimeUnit.SECONDS));
            assertEquals("list", update().id());

            transcript(dialogue, 1500, 1700, "嗯。");
            transcript(dialogue, 4200, 4500, "等一下，改到");
            delegate(dialogue, "change", 5400);
            Update interrupted = update();
            playback.acknowledged(interrupted.event());
            assertNull(requests.poll(600, TimeUnit.MILLISECONDS));
            transcript(dialogue, 4500, 5300, "星期日。");
            assertEquals("等一下，改到星期日。", requests.poll(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void doesNotGiveLunaAnUnspokenConfirmationFromCancelledTts() throws Exception {
        var started = new CountDownLatch(1);
        var calls = new LinkedBlockingQueue<java.util.List<LunaOrderAgent.Message>>();
        try (var dialogue = dialogue(context -> {
            calls.add(context);
            return context.size() == 1 ? "已改到周五。" : "已改到周日。";
        }, sentence -> {
            if (sentence.equals("已改到周五。")) {
                started.countDown();
                new CountDownLatch(1).await();
            }
            return new byte[320];
        })) {
            transcript(dialogue, 100, 400, "把订单改到周五");
            delegate(dialogue, "first", 1000);
            assertTrue(started.await(2, TimeUnit.SECONDS));
            transcript(dialogue, 2100, 3000, "改到星期日");
            delegate(dialogue, "second", 3500);
            assertEquals(1, calls.poll(1, TimeUnit.SECONDS).size());
            var next = calls.poll(2, TimeUnit.SECONDS);
            assertEquals("改到星期日", next.get(next.size() - 1).content());
            assertFalse(next.stream().anyMatch(message -> message.role().equals("assistant")));
            assertTrue(next.stream().anyMatch(message -> message.content().contains("未生效")));
        }
    }

    @Test
    void closingAQueuedJobLetsAnotherCallUseItsSlot() throws Exception {
        var release = occupyWorkers();
        var entered = new CountDownLatch(1);
        try (var abandoned = dialogue(context -> {
            throw new AssertionError("Closed queued job must not run");
        }, sentence -> new byte[320]);
             var fresh = dialogue(context -> {
                 entered.countDown();
                 return "新结果。";
             }, sentence -> new byte[320])) {
            transcript(abandoned, 0, 100, "已挂断");
            delegate(abandoned, "abandoned", 100);
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getQueue().size() == 1);

            abandoned.close();
            assertTrue(workers.getQueue().isEmpty());
            transcript(fresh, 0, 100, "新的查询");
            delegate(fresh, "fresh", 100);
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getQueue().size() == 1);
            release.countDown();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void replacingAQueuedJobRemovesTheOldTaskBeforeTheNewOneEnters() throws Exception {
        var release = occupyWorkers();
        try (var dialogue = dialogue(context -> "回复。", sentence -> new byte[320])) {
            transcript(dialogue, 0, 100, "先查询");
            delegate(dialogue, "old", 100);
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getQueue().size() == 1);
            Runnable previous = workers.getQueue().peek();

            transcript(dialogue, 150, 200, "重新查询");
            delegate(dialogue, "new", 200);
            assertTrue(workers.getQueue().isEmpty());
            await().atMost(Duration.ofSeconds(2)).until(() -> workers.getQueue().size() == 1);
            assertNotSame(previous, workers.getQueue().peek());
        } finally {
            release.countDown();
        }
    }

    private CountDownLatch occupyWorkers() throws InterruptedException {
        var release = new CountDownLatch(1);
        for (int index = 0; index < workers.getCorePoolSize(); index++) {
            var ready = new CountDownLatch(1);
            workers.execute(() -> {
                ready.countDown();
                try {
                    release.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(ready.await(2, TimeUnit.SECONDS));
        }
        return release;
    }

    private LiveClientDialogue dialogue(LiveClientDialogue.Reply agent, LiveClientDialogue.Synthesize tts) {
        return new LiveClientDialogue("test", playback, agent, tts,
                new LiveClientDialogue.Workers(workers, workers, new java.util.concurrent.Semaphore(40)), timer, null);
    }

    private static void transcript(LiveClientDialogue dialogue, int start, int end, String text) {
        dialogue.transcript(JSON.createObjectNode().put("event_id", "ts-" + end)
                .put("start_ms", start).put("end_ms", end).put("delta", text));
    }

    private static void delegate(LiveClientDialogue dialogue, String id, int offset) {
        var event = JSON.createObjectNode().put("offset_ms", offset);
        event.putObject("delegation").put("target", "client").put("id", id);
        dialogue.delegated(event);
    }

    private Update update() throws InterruptedException {
        return Objects.requireNonNull(notifications.poll(3, TimeUnit.SECONDS), "timeout on Live notification");
    }

    private record Update(String type, String event, String id, String content) {}

    private final class Output implements SpeechBackend.Output {
        @Override public void play(long generation, byte[] pcm, int rate) {}
        @Override public boolean offerModelAudio(long offered, byte[] pcm, int rate, Runnable sent) {
            assertEquals(generation.get(), offered);
            agentReceipts.add(sent);
            return true;
        }
        @Override public void transcript(long generation, String text) {}
        @Override public long interrupt(String reason) {
            return generation.incrementAndGet();
        }
    }
}
