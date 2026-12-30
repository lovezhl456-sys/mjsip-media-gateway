package com.remond.speechgateway.provider.atd.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.atd.inference.LoopbackInference;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static com.remond.speechgateway.provider.atd.control.InferenceScheduler.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class InferenceSchedulerTest {
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final InferenceScheduler tasks = new InferenceScheduler(callbacks::add);
    private final List<String> completed = new ArrayList<>();

    @AfterEach void close() { tasks.close(); }

    private InferenceScheduler.Ticket submit(InferenceScheduler.Stage stage, String name) {
        return tasks.schedule(stage, () -> name, (value, error) -> {
            assertNull(error);
            completed.add(value);
        });
    }

    // 主动推进通话事件循环，精确控制调度时序，无须猜测模型耗时。
    private void deliver(int count) throws InterruptedException {
        for (int i = 0; i < count; i++) {
            Runnable callback = callbacks.poll(3, TimeUnit.SECONDS);
            assertNotNull(callback, "缺少推理完成回调");
            callback.run();
        }
    }

    @Test void finalBypassesTheFairnessLimitAndPreviewRunsAfterOrdinaryJobs() throws Exception {
        submit(CONTINUE, "running");
        submit(PREVIEW, "preview");
        submit(PARTIAL, "partial");
        submit(FIRST, "first");
        submit(FINAL, "end-1");
        submit(FINAL, "end-2");
        submit(FINAL, "end-3");
        deliver(7);
        assertEquals(List.of("running", "end-1", "end-2", "end-3", "partial", "first", "preview"), completed);
    }

    @Test void upgradingPartialAndPromotingPreviewApplyWhileWaiting() throws Exception {
        submit(CONTINUE, "running");
        submit(CONTINUE, "continuation");
        submit(PREVIEW, "promoted").promote();
        submit(PARTIAL, "final").prioritizeFinal();
        deliver(4);
        assertEquals(List.of("running", "final", "promoted", "continuation"), completed);
    }

    @Test void cancellationSkipsQueuedWorkAndSuppressesLateResultsWithoutBlockingNext() throws Exception {
        submit(PARTIAL, "stale").cancel();
        var discarded = tasks.schedule(FINAL, () -> "unwanted", (value, error) -> fail("旧任务回调泄漏"));
        discarded.cancel();
        submit(FIRST, "current");
        deliver(2);
        assertEquals(List.of("current"), completed);
    }

    @Test void cancellingOldHttpRequestReleasesDeviceButKeepsShortAndNewFinalAlive() throws Exception {
        var oldStarted = new CountDownLatch(1);
        var shortStarted = new CountDownLatch(1);
        var finalStarted = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        var releaseNew = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var workers = Executors.newFixedThreadPool(3);
        server.setExecutor(workers);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                boolean old = exchange.getRequestBody().readAllBytes()[0] == 1;
                boolean brief = exchange.getRequestURI().getPath().equals("/v1/short-asr");
                (old ? oldStarted : brief ? shortStarted : finalStarted).countDown();
                if (!(old ? releaseOld : releaseNew).await(8, TimeUnit.SECONDS)) return;
                String response = brief ? "{\"text\":\"short\"}" : "{\"text\":\"final\"}";
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var client = new LoopbackInference(server.getAddress().getPort(), new ObjectMapper())) {
            byte[] oldAudio = new byte[640];
            oldAudio[0] = 1;
            var old = tasks.schedule(PARTIAL, () -> client.recognize(oldAudio, false),
                    (value, error) -> fail("已取消的旧稿不能发布"));
            assertTrue(oldStarted.await(3, TimeUnit.SECONDS));
            tasks.brief(() -> client.recognize(new byte[640], true), (value, error) -> {
                assertNull(error);
                completed.add(value);
            });
            assertTrue(shortStarted.await(3, TimeUnit.SECONDS));
            tasks.schedule(FINAL, () -> client.recognize(new byte[1280], false), (value, error) -> {
                assertNull(error);
                completed.add(value);
            });
            // 服务端仍未返回旧结果。只有主动断开对应 HTTP，下一项才有机会启动。
            old.cancel();
            deliver(1);
            assertTrue(finalStarted.await(3, TimeUnit.SECONDS));
            old.cancel();
            releaseNew.countDown();
            deliver(2);
            assertEquals(Set.of("short", "final"), Set.copyOf(completed));
        } finally {
            releaseOld.countDown();
            releaseNew.countDown();
            server.stop(0);
            workers.shutdownNow();
        }
    }

    @Test void queueIsBoundedAndCancelledTicketsFreeCapacity() throws Exception {
        submit(FIRST, "running");
        var discarded = submit(CONTINUE, "discard");
        for (int i = 0; i < 7; i++) submit(CONTINUE, "queued-" + i);
        assertThrows(RejectedExecutionException.class, () -> submit(PARTIAL, "overflow"));
        discarded.cancel();
        submit(FINAL, "urgent");
        deliver(9);
        assertEquals("urgent", completed.get(1));
        assertEquals("queued-6", completed.get(8));
    }

    @Test void shortRecognitionCanFinishWhileDeviceIsBlockedAndFailureReleasesLane() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        tasks.schedule(PARTIAL, () -> {
            started.countDown();
            release.await();
            throw new IOException("synthetic");
        }, (value, error) -> {
            assertNull(value);
            assertInstanceOf(IOException.class, error);
            completed.add("failed");
        });
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS));
            submit(FINAL, "next");
            tasks.brief(() -> "short", (value, error) -> {
                assertNull(error);
                completed.add(value);
            });
            deliver(1);
            assertEquals(List.of("short"), completed);
        } finally {
            release.countDown();
        }
        deliver(2);
        assertEquals(List.of("short", "failed", "next"), completed);
    }

    @Test void aBoundedCheckCanExpireBeforeExecutionWithoutBlockingNormalWork() throws Exception {
        var release=new CountDownLatch(1);
        tasks.brief(()->release.await(3,TimeUnit.SECONDS),(v,e)->completed.add("brief"));
        try {
            tasks.brief(40,()->{ throw new AssertionError("过期任务不可再启动"); },
                    value->completed.add(value==null?"timeout":"unexpected"));
            deliver(1);
            assertEquals(List.of("timeout"),completed);
        } finally { release.countDown(); }
        deliver(1);
        submit(FINAL,"final");
        deliver(1);
        assertEquals(List.of("timeout","brief","final"),completed);
    }

    @Test void anOptionalWordComparisonCannotEvictAnAlreadyPostedTranscriptReview() throws Exception {
        // 不用碰运气等线程撞在一起。第一条已排入通话循环，在消费之前再提交独立的同音复核。
        tasks.brief(1000,()->"主稿复核",completed::add);
        var earlier=callbacks.poll(2,TimeUnit.SECONDS);
        assertNotNull(earlier);
        tasks.brief(1000,()->"同音对照",completed::add);
        earlier.run();
        deliver(1);
        assertEquals(List.of("主稿复核","同音对照"),completed);
    }

    @Test void cancellingOneBoundedCheckDoesNotSuppressOtherOwnersOrReleaseItsLateResult() throws Exception {
        tasks.brief(1000,()->"保留",completed::add);
        var keep=callbacks.poll(2,TimeUnit.SECONDS);
        var cancel=tasks.brief(1000,()->"撤销",completed::add);
        var stale=callbacks.poll(2,TimeUnit.SECONDS);
        assertNotNull(keep);
        assertNotNull(stale);
        tasks.brief(1000,()->"新检查",completed::add);
        cancel.run();
        stale.run();
        keep.run();
        deliver(1);
        assertEquals(List.of("保留","新检查"),completed);
    }

    @Test void expiredCheckStillReportsTimeoutWhenAnotherCheckIsQueued() throws Exception {
        var release=new CountDownLatch(1);
        tasks.brief(()->release.await(3,TimeUnit.SECONDS),(v,e)->completed.add("在途结束"));
        try {
            tasks.brief(50,()->"不应执行",v->completed.add(v==null?"丢弃可选比对":v));
            tasks.brief(2000,()->"另一份复核",completed::add);
            deliver(1);
            assertEquals(List.of("丢弃可选比对"),completed);
        } finally { release.countDown(); }
        deliver(2);
        assertEquals(List.of("丢弃可选比对","在途结束","另一份复核"),completed);
    }

    @Test void closeSuppressesABoundedCheckAlreadyPostedToTheCallLoop() throws Exception {
        tasks.brief(180,()->"discard",completed::add);
        Runnable posted=callbacks.poll(2,TimeUnit.SECONDS);
        assertNotNull(posted);
        tasks.close();
        posted.run();
        assertTrue(completed.isEmpty());
    }

    @Test void closeSuppressesAlreadyDispatchedResultsAndRejectsNewWork() throws Exception {
        submit(FIRST, "stale");
        Runnable posted = callbacks.poll(3, TimeUnit.SECONDS);
        assertNotNull(posted);
        tasks.close();
        posted.run();
        assertTrue(completed.isEmpty());
        assertThrows(RejectedExecutionException.class, () -> submit(FINAL, "new"));
    }
}
