package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.network.deprecated.RtpPortManager;
import org.restcomm.media.core.network.deprecated.UdpManager;
import org.restcomm.media.core.network.deprecated.channel.Channel;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.ServiceScheduler;
import org.restcomm.media.core.scheduler.Task;
import org.restcomm.media.core.scheduler.WallClock;

class MediaCoreSchedulerLifecycleTest {
    private final PriorityQueueScheduler scheduler = new PriorityQueueScheduler(
            new WallClock(), 2, 1, "lifecycle-test", new PriorityQueueScheduler.Observer() {});

    @Test
    void lateMixerStillLeavesTimeForCallbacksBeforeCatchingUp() throws Exception {
        var end = new AtomicLong();
        var next = new AtomicLong();
        var completed = new CountDownLatch(1);
        scheduler.start();
        try {
            scheduler.submit(task(PriorityQueueScheduler.OUTPUT_QUEUE, () -> {
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(85);
                while (System.nanoTime() < until) LockSupport.parkNanos(until - System.nanoTime());
                scheduler.submit(task(PriorityQueueScheduler.INPUT_QUEUE, () -> {
                    next.set(System.nanoTime());
                    completed.countDown();
                }), PriorityQueueScheduler.INPUT_QUEUE);
                end.set(System.nanoTime());
            }), PriorityQueueScheduler.OUTPUT_QUEUE);
            assertThat(completed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(next.get() - end.get()).as("前一轮输出结束到下一轮输入的交接时间")
                    .isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(2));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void schedulerReusesTasksAndReapsWorkersAcrossTwentyStarts() throws Exception {
        var ran = new CountDownLatch(20);
        Task task = task(PriorityQueueScheduler.RECEIVER_QUEUE, ran::countDown);
        for (int iteration = 0; iteration < 20; iteration++) {
            scheduler.start();
            try {
                long expected = 19L - iteration;
                scheduler.submit(task, PriorityQueueScheduler.RECEIVER_QUEUE);
                await().atMost(Duration.ofSeconds(1)).until(() -> ran.getCount() == expected);
            } finally {
                scheduler.stop();
            }
            assertThat(Thread.getAllStackTraces().keySet())
                    .noneMatch(thread -> thread.getName().startsWith("lifecycle-test-"));
        }
    }

    @Test
    void schedulerSurfacesTimeoutAndRefusesRestartUntilTheTaskLeaves() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        scheduler.start();
        try {
            scheduler.submit(task(PriorityQueueScheduler.MIXER_MIX_QUEUE, () -> {
                entered.countDown();
                while (release.getCount() != 0) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    Thread.interrupted();
                }
            }), PriorityQueueScheduler.MIXER_MIX_QUEUE);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(scheduler::stop).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("did not stop");
            assertThat(scheduler.isHealthy()).isFalse();
            assertThatThrownBy(scheduler::start).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("has not been reaped");
        } finally {
            release.countDown();
            scheduler.stop();
        }
        scheduler.start();
        scheduler.stop();
    }

    @Test
    void unexpectedWorkerExitMakesTheSchedulerUnhealthy() {
        scheduler.start();
        try {
            scheduler.submit(task(PriorityQueueScheduler.MIXER_MIX_QUEUE, () -> {
                throw new AssertionError("worker failure fixture");
            }), PriorityQueueScheduler.MIXER_MIX_QUEUE);
            await().atMost(Duration.ofSeconds(1)).until(() -> !scheduler.isHealthy());
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void failedUdpStartupCanBeRetriedAfterItsServiceStarts() throws Exception {
        var service = new ServiceScheduler();
        var ports = new RtpPortManager(42_000, 42_198);
        var udp = new UdpManager(service, ports, ports);
        assertThatThrownBy(udp::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UDP polling");
        service.start();
        try {
            udp.start();
            try (var socket = udp.open(mock(Channel.class), UdpManager.ChannelRole.RTP).channel()) {
                assertThat(udp.registeredChannels(0, UdpManager.ChannelRole.RTP)).isEqualTo(1);
            }
        } finally {
            udp.stop();
            service.stop();
            assertThat(service.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Task task(int queue, Runnable action) {
        return new Task() {
            @Override public int getQueueNumber() { return queue; }
            @Override public long perform() {
                action.run();
                return 0;
            }
        };
    }
}
