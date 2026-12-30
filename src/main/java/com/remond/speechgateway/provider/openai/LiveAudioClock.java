package com.remond.speechgateway.provider.openai;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.netty.channel.EventLoop;
import io.netty.channel.nio.NioEventLoopGroup;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Route-local audio schedulers. A call stays on one lane for its lifetime. */
final class LiveAudioClock implements AutoCloseable {
    private static final int SHARDS = 4;
    private final NioEventLoopGroup group;
    private final List<Lane> lanes;
    private final AtomicInteger next = new AtomicInteger();

    LiveAudioClock(MeterRegistry registry, String route) {
        AtomicInteger threadIds = new AtomicInteger();
        ThreadFactory threads = task -> {
            Thread thread = new Thread(task, "gateway-live-audio-" + route + "-" + threadIds.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        // A selector timeout keeps short media deadlines precise on hosts that coalesce parked-thread timers.
        group = new NioEventLoopGroup(SHARDS, threads);
        var configured = new ArrayList<Lane>(SHARDS);
        for (int index = 0; index < SHARDS; index++) {
            configured.add(new Lane(group.next(), registry, route, Integer.toString(index)));
        }
        lanes = List.copyOf(configured);
    }

    Lane assign() {
        return lanes.get(Math.floorMod(next.getAndIncrement(), lanes.size()));
    }

    @Override
    public void close() {
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }

    static final class Lane {
        private final EventLoop executor;
        private final Timer lateness;
        private final Counter missed;
        private final Counter inputDrops;
        private final Counter sendDrops;

        private Lane(EventLoop executor, MeterRegistry registry, String route, String shard) {
            this.executor = executor;
            String[] tags = {"called_number", route, "shard", shard};
            lateness = registry.timer("speech.gateway.live.audio.tick.late", tags);
            missed = registry.counter("speech.gateway.live.audio.tick.missed", tags);
            inputDrops = registry.counter("speech.gateway.live.audio.input.dropped", tags);
            sendDrops = registry.counter("speech.gateway.live.audio.send.dropped", tags);
        }

        ScheduledFuture<?> schedule(Runnable task, long delayNanos) {
            if (executor.isShuttingDown()) {
                throw new RejectedExecutionException("Live audio clock is closed");
            }
            return executor.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
        }

        void late(long nanos) {
            lateness.record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
        }

        void missed(long count) {
            missed.increment(count);
        }

        void inputDropped(long count) {
            inputDrops.increment(count);
        }

        void sendDropped() {
            sendDrops.increment();
        }
    }
}
