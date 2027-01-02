package com.remond.speechgateway.service;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.AsrProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class InputObserversTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final AtomicInteger healthy = new AtomicInteger();
    private final AsrProvider slow = new AsrProvider() {
        @Override public void accept(String id, long generation, PcmPacket packet) {
            events.add(generation + "/" + packet.timestampNs());
            if (packet.timestampNs() == 0) {
                entered.countDown();
                try { assertThat(release.await(6, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException shutdown) { events.add("cancel"); }
            }
        }
        @Override public void interrupt(String id, long generation, String reason) { events.add("cut/" + generation); }
        @Override public void close(String id) { events.add("close"); }
    };
    private final SpeechPipeline pipeline = new SpeechPipeline(
            List.of(slow, (id, gen, packet) -> healthy.incrementAndGet()), List.of(), List.of(), null, meters);

    private void frame(long generation, long marker) {
        pipeline.onAudio("demo", generation, new PcmPacket(new byte[320], 8000, marker));
    }

    private void block() throws InterruptedException {
        pipeline.onSessionStarted("demo", 8000);
        frame(1, 0);
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
    }

    @AfterEach void cleanup() {
        release.countDown();
        pipeline.onSessionClosed("demo");
        meters.close();
    }

    @Test void slowObserverCannotDelayOthersOrReceiveQueuedFramesAfterACut() throws Exception {
        block();
        frame(1, 1);
        await().untilAsserted(() -> assertThat(healthy).hasValue(2));
        pipeline.onInterrupt("demo", 2, "barge");
        frame(1, 2);
        frame(2, 3);
        await().untilAsserted(() -> assertThat(healthy).hasValue(3));
        release.countDown();
        await().untilAsserted(() -> assertThat(events).containsExactly("1/0", "cut/2", "2/3"));
        assertThat(meters.get("speech.gateway.observer.dropped").tag("reason", "cancelled").counter().count())
                .isEqualTo(1);
    }

    @Test void discardsOldestOnOverflowAndRetainsLatestGenerationNotification() throws Exception {
        block();
        for (int n = 1; n <= InputObservers.CAPACITY + 3; n++) {
            pipeline.onInterrupt("demo", n + 1, "handoff", false);
            frame(n + 1, n);
        }
        release.countDown();
        await().untilAsserted(() -> assertThat(events).hasSize(1 + 2 * InputObservers.CAPACITY));
        assertThat(events).startsWith("1/0", "cut/5", "5/4")
                .endsWith("cut/20", "20/19").doesNotContain("2/1", "3/2", "4/3");
        assertThat(meters.get("speech.gateway.observer.dropped").tag("reason", "overflow").counter().count())
                .isGreaterThanOrEqualTo(3);
    }

    @Test void closeCancelsInFlightObserverAndRejectsLateAudio() throws Exception {
        block();
        frame(1, 1);
        pipeline.onSessionClosed("demo");
        pipeline.onSessionClosed("demo");
        frame(1, 2);
        assertThat(events).containsExactly("1/0", "cancel", "close");
        pipeline.onSessionStarted("demo", 8000);
        frame(1, 3);
        await().untilAsserted(() -> assertThat(events).endsWith("1/3"));
    }

    @Test void lateCleanupCannotCloseAnotherSessionWithReusedId() throws Exception {
        var closing = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        AsrProvider uncooperative = new AsrProvider() {
            @Override public void accept(String id, long gen, PcmPacket frame) {}
            @Override public void close(String id) {
                closing.countDown();
                try { assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                finished.countDown();
            }
        };
        var p = new SpeechPipeline(List.of(uncooperative), List.of(), List.of(), null, meters);
        p.onSessionStarted("same", 8000);
        try {
            p.onSessionClosed("same");
            assertThat(closing.getCount()).isZero();
            assertThatThrownBy(() -> p.onSessionStarted("same", 8000)).isInstanceOf(IllegalStateException.class);
            assertThat(meters.get("speech.gateway.observer.failures").tag("stage", "timeout").counter().count())
                    .isEqualTo(1);
        } finally { release.countDown(); }
        assertThat(finished.await(1, TimeUnit.SECONDS)).isTrue();
        await().untilAsserted(() -> assertThatCode(() -> p.onSessionStarted("same", 8000)).doesNotThrowAnyException());
        p.onSessionClosed("same");
    }
}
