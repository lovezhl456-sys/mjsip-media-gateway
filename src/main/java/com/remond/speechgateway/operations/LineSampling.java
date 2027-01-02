package com.remond.speechgateway.operations;

import com.remond.speechgateway.service.GatewaySession;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 观测侧只发布不可变快照。按会话对象区分重建的通话，不持有呼控、轨迹或媒体时钟的锁。 */
final class LineSampling implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LineSampling.class);
    private static final long READ_BUDGET_NS = TimeUnit.MILLISECONDS.toNanos(40);

    record Reading(Map<String, Long> values, long received, long at, String status) {
        Reading status(String next) { return new Reading(values, received, at, next); }
    }

    static final class Slot {
        private volatile Reading current = new Reading(Map.of(), -1, 0, "pending");
        private CountDownLatch pending;
        private boolean failed;

        Reading read() { return current; }

        synchronized CountDownLatch request(GatewaySession session, Channel source) {
            if (pending != null) return pending;
            var done = new CountDownLatch(1);
            pending = done;
            current = current.status("pending");
            try {
                source.pool.execute(() -> sample(session, source, done));
            } catch (RejectedExecutionException full) {
                current = current.status("busy");
                pending = null;
                done.countDown();
            }
            return done;
        }

        private void sample(GatewaySession session, Channel source, CountDownLatch done) {
            try {
                if (!session.isActive()) return;
                var values = Map.copyOf(source.collect.apply(session));
                long count = source.audio ? session.receivedRtpPackets() : -1;
                if (!session.isActive()) return;
                current = new Reading(values, count, System.currentTimeMillis(), "ok");
                failed = false;
            } catch (RuntimeException | LinkageError unavailable) {
                current = current.status("failed");
                if (!failed) {
                    log.warn("root={} leg={} sample={} failure={}", session.trace().rootId(), session.trace().name(),
                            source.audio ? "audio" : "acoustic", unavailable.getClass().getSimpleName());
                    failed = true;
                }
            } finally {
                synchronized (this) {
                    pending = null;
                    done.countDown();
                }
            }
        }
    }

    // 第三方声学回调即使迟迟不返回也不能占完收包计数的工作线程。
    private static final class Channel {
        final boolean audio;
        final Function<GatewaySession, Map<String, Long>> collect;
        final ThreadPoolExecutor pool;

        Channel(boolean audio, int workers, int capacity) {
            this.audio = audio;
            this.collect = audio ? GatewaySession::audioMetrics : GatewaySession::acousticMetrics;
            String name = audio ? "audio-sample-" : "acoustic-sample-";
            pool = new ThreadPoolExecutor(workers, workers, 10, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(capacity), Thread.ofVirtual().name(name, 0).factory());
            pool.allowCoreThreadTimeOut(true);
        }
    }

    record Sample(GatewaySession session, Slot audio, Slot acoustic) {}
    private record Slots(Slot audio, Slot acoustic) {}
    private final Map<GatewaySession, Slots> last = new WeakHashMap<>();
    private final Channel audio;
    private final Channel acoustic;

    LineSampling() { this(8, 32); }
    LineSampling(int workers, int capacity) {
        audio = new Channel(true, workers, capacity);
        acoustic = new Channel(false, workers, capacity);
    }

    List<Sample> read(List<GatewaySession> sessions) {
        long until = System.nanoTime() + READ_BUDGET_NS;
        var batch = new ArrayList<Sample>();
        var wait = new ArrayList<CountDownLatch>();
        for (var session : sessions) {
            Slots slots;
            synchronized (last) {
                slots = last.computeIfAbsent(session, ignored -> new Slots(new Slot(), new Slot()));
            }
            batch.add(new Sample(session, slots.audio, slots.acoustic));
            wait.add(slots.audio.request(session, audio));
            wait.add(slots.acoustic.request(session, acoustic));
        }
        // 整个工作区共享一次短暂等待。超时保留上次成功的值和原时间，不重发采样。
        try {
            for (var done : wait) {
                if (!done.await(until - System.nanoTime(), TimeUnit.NANOSECONDS)) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return batch;
    }

    @Override public void close() {
        audio.pool.shutdownNow();
        acoustic.pool.shutdownNow();
        synchronized (last) { last.clear(); }
    }
}
