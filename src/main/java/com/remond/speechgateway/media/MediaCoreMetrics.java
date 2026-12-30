package com.remond.speechgateway.media;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import org.restcomm.media.core.network.deprecated.UdpManager;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.ServiceScheduler;

final class MediaCoreMetrics {
    private static final String PREFIX = "speech.gateway.media.";
    private static final String[] PHASES = {
        "heartbeat", "receiver", "sender", "management", "udp", "input", "mixer", "output"
    };

    private final MeterRegistry registry;
    // 20 毫秒为一帧。这里只记录间隔，不改变会话的静音、丢帧和超时判断。
    private static final long GAP_NANOS = TimeUnit.MILLISECONDS.toNanos(60);
    private final Timer callbackAge;
    private final Counter delayedCallbacks;
    private final Timer openLockWait;
    private final Timer openLockHold;
    private final Timer openSdpParse;
    private final Timer openBind;

    MediaCoreMetrics(MeterRegistry registry, int shardCount, Supplier<List<MediaCoreRuntime.Shard>> shards,
            Supplier<UdpManager> udp) {
        this.registry = registry;
        callbackAge = registry.timer(PREFIX + "callback.age");
        delayedCallbacks = registry.counter(PREFIX + "callback.delays");
        openLockWait = registry.timer(PREFIX + "open.duration", "phase", "lock_wait");
        openLockHold = registry.timer(PREFIX + "open.duration", "phase", "lock_hold");
        openSdpParse = registry.timer(PREFIX + "open.duration", "phase", "sdp_parse");
        openBind = registry.timer(PREFIX + "open.duration", "phase", "bind");
        for (int index = 0; index < shardCount && index < 4; index++) {
            final int id = index;
            String tag = Integer.toString(id);
            Gauge.builder(PREFIX + "shard.active", shards, current -> {
                var list = current.get();
                return id < list.size() ? list.get(id).occupied().get() - list.get(id).closing().get() : 0;
            }).tag("shard", tag).strongReference(true).register(registry);
            Gauge.builder(PREFIX + "shard.closing", shards, current -> {
                var list = current.get();
                return id < list.size() ? list.get(id).closing().get() : 0;
            }).tag("shard", tag).strongReference(true).register(registry);
            Gauge.builder(PREFIX + "shard.healthy", shards, current -> {
                var list = current.get();
                return id < list.size() && list.get(id).scheduler().isHealthy() ? 1 : 0;
            }).tag("shard", tag).strongReference(true).register(registry);
            Gauge.builder(PREFIX + "shard.ready", shards, current -> {
                var list = current.get();
                return id < list.size() && list.get(id).isReady(System.nanoTime()) ? 1 : 0;
            }).tag("shard", tag).strongReference(true).register(registry);
        }
        for (int index = 0; index < ServiceScheduler.POOL_SIZE; index++) {
            final int id = index;
            for (var role : UdpManager.ChannelRole.values()) {
                Gauge.builder(PREFIX + "udp.registrations", udp, current -> {
                    UdpManager manager = current.get();
                    return manager == null ? 0 : manager.registeredChannels(id, role);
                }).tags("selector", Integer.toString(id), "kind", role.name())
                        .strongReference(true).register(registry);
            }
        }
    }

    // 从 PCM 接收端采集时刻算到业务回调开始，包含拷贝、录音登记和排队时间。
    void callbackStarted(long capturedAt) {
        long elapsed = System.nanoTime() - capturedAt;
        if (elapsed < 0) return;
        callbackAge.record(elapsed, TimeUnit.NANOSECONDS);
        if (elapsed >= GAP_NANOS) delayedCallbacks.increment();
    }

    void openedUnderLock(long waiting, long holding) {
        openLockWait.record(waiting, TimeUnit.NANOSECONDS);
        openLockHold.record(holding, TimeUnit.NANOSECONDS);
    }

    void parsedSdp(long started) {
        openSdpParse.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }

    void boundTransport(long started) {
        openBind.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }

    PriorityQueueScheduler.Observer schedulerObserver(int index, AtomicLong lastOutput) {
        String tag = Integer.toString(index);
        Timer[] timers = new Timer[PHASES.length];
        for (int i = 0; i < PHASES.length; i++) {
            timers[i] = registry.timer(PREFIX + "shard.phase", "shard", tag, "phase", PHASES[i]);
        }
        Counter overruns = registry.counter(PREFIX + "shard.overruns", "shard", tag);
        Timer interval = registry.timer(PREFIX + "shard.output.interval", "shard", tag);
        Counter gaps = registry.counter(PREFIX + "shard.output.gaps", "shard", tag);
        Counter stopTimeouts = registry.counter(PREFIX + "shard.stop.timeouts", "shard", tag);
        return new PriorityQueueScheduler.Observer() {
            // 首次回调之前的容器准备时间不计入运行中的调度间隔。
            private boolean started;
            @Override public void phase(int queue, long elapsedNanos) {
                if (queue == PriorityQueueScheduler.OUTPUT_QUEUE) {
                    long now = System.nanoTime();
                    long elapsed = now - lastOutput.getAndSet(now);
                    if (started && elapsed >= 0) {
                        interval.record(elapsed, TimeUnit.NANOSECONDS);
                        if (elapsed >= GAP_NANOS) gaps.increment();
                    }
                    started = true;
                }
                timers[queue + 1].record(elapsedNanos, TimeUnit.NANOSECONDS);
            }
            @Override public void overrun() {
                overruns.increment();
            }
            @Override public void stopTimeout() {
                stopTimeouts.increment();
            }
        };
    }

    UdpManager.PollObserver udpObserver(IntConsumer completedPoll) {
        Timer[] polls = new Timer[ServiceScheduler.POOL_SIZE];
        Counter[] failures = new Counter[polls.length];
        for (int index = 0; index < polls.length; index++) {
            String selector = Integer.toString(index);
            polls[index] = registry.timer(PREFIX + "udp.poll", "selector", selector);
            failures[index] = registry.counter(PREFIX + "udp.failures", "selector", selector);
        }
        return new UdpManager.PollObserver() {
            @Override public void completed(int selector) {
                completedPoll.accept(selector);
            }
            @Override public void polled(int selector, long elapsedNanos) {
                if (selector < polls.length) {
                    polls[selector].record(elapsedNanos, TimeUnit.NANOSECONDS);
                }
            }
            @Override public void failed(int selector) {
                if (selector < failures.length) {
                    failures[selector].increment();
                }
            }
        };
    }
}
