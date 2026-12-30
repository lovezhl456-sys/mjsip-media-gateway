package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;

class MediaTimingTest {
    private static final String PREFIX = "speech.gateway.media.";

    @Test
    void startupAndNonOutputQueuesDoNotInflateOutputIntervals() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new MediaCoreMetrics(registry, 0, List::of, () -> null);
            var last = new AtomicLong();
            var observer = metrics.schedulerObserver(0, last);
            var gaps = registry.get(PREFIX + "shard.output.gaps").tag("shard", "0").counter();
            var interval = registry.get(PREFIX + "shard.output.interval").timer();
            observer.phase(PriorityQueueScheduler.OUTPUT_QUEUE, 1);
            long first = last.get();
            observer.phase(PriorityQueueScheduler.INPUT_QUEUE, 1);
            assertThat(last.get()).isEqualTo(first);
            assertThat(interval.count()).isZero();
            last.set(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(65));
            observer.phase(PriorityQueueScheduler.OUTPUT_QUEUE, 1);
            assertThat(gaps.count()).isOne();
            assertThat(interval.count()).isOne();
            assertThat(interval.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(65);
        } finally {
            registry.close();
        }
    }

    @Test
    void callbacksReportAgeIndependentlyOfOutputAndIgnoreFutureTime() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new MediaCoreMetrics(registry, 0, List::of, () -> null);
            metrics.callbackStarted(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(90));
            metrics.callbackStarted(System.nanoTime() + TimeUnit.DAYS.toNanos(1));
            assertThat(registry.get(PREFIX + "callback.delays").counter().count()).isOne();
            assertThat(registry.get(PREFIX + "callback.age").timer().count()).isOne();
        } finally {
            registry.close();
        }
    }
}
