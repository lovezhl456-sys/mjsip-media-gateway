package com.remond.speechgateway.media;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import org.restcomm.media.core.scheduler.ServiceScheduler;

/** Readiness for the shared selectors used to register RTP and RTCP channels. */
final class UdpPollProgress {

    private static final int STALL_SECONDS = 2;
    private static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(STALL_SECONDS);

    private final ServiceScheduler scheduler;
    private final long started = System.nanoTime();
    private final AtomicLongArray lastPolls = new AtomicLongArray(ServiceScheduler.POOL_SIZE);
    private final CountDownLatch firstPolls = new CountDownLatch(lastPolls.length());

    UdpPollProgress(ServiceScheduler scheduler) {
        this.scheduler = scheduler;
    }

    void recordPoll(int selector) {
        // Each selector has a single scheduled poll task. Zero means that it has never completed.
        boolean first = lastPolls.get(selector) == 0;
        lastPolls.set(selector, elapsed());
        if (first) {
            firstPolls.countDown();
        }
    }

    void awaitStartup() {
        try {
            if (!firstPolls.await(STALL_SECONDS, TimeUnit.SECONDS) || !isReady()) {
                throw new IllegalStateException("Media Core UDP selector 未能开始轮询");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Media Core UDP selector 启动时被中断", error);
        }
    }

    boolean isReady() {
        if (!scheduler.isRunning()) {
            return false;
        }
        long now = elapsed();
        for (int selector = 0; selector < lastPolls.length(); selector++) {
            long last = lastPolls.get(selector);
            if (last == 0 || now - last >= STALL_NANOS) {
                return false;
            }
        }
        return true;
    }

    private long elapsed() {
        return System.nanoTime() - started + 1;
    }
}
