package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.Task;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.spi.memory.Frame;

class MediaCorePcmSourceTest {

    @Test
    void thePromptWindowIsBoundedByTheActualQueue() {
        for (int frames : new int[]{1, 2, 5, 10, 500}) {
            var source = new MediaCorePcmSource(1, frames, new ManualScheduler(), () -> {});
            assertThat(source.promptWindowFrames()).isEqualTo(Math.min(frames, 6));
        }
    }

    @Test
    void schedulesTheFirstFrameAfterEachIdlePeriodAndPacesTheRest() {
        ManualScheduler scheduler = new ManualScheduler();
        MediaCorePcmSource source = new MediaCorePcmSource(1, 4, scheduler, () -> {});
        source.activate();
        assertThat(scheduler.tasks).isEmpty();

        assertThat(source.offer(1, pcm(11))).isTrue();
        assertThat(source.offer(1, pcm(22))).isTrue();
        assertThat(scheduler.tasks).hasSize(1);
        scheduler.runOne();
        assertFrame(source, 11);
        assertThat(source.input().isEmpty()).isTrue();
        scheduler.runOne();
        assertFrame(source, 22);
        assertThat(scheduler.tasks).isEmpty();

        assertThat(source.offer(1, pcm(33))).isTrue();
        scheduler.runOne();
        assertFrame(source, 33);
        assertThat(scheduler.tasks).isEmpty();
    }

    @Test
    void interruptClearsPendingAndMixerInputWithoutStallingNewAudio() {
        ManualScheduler scheduler = new ManualScheduler();
        AtomicInteger drops = new AtomicInteger();
        MediaCorePcmSource source = new MediaCorePcmSource(2, 4, scheduler, drops::incrementAndGet);
        source.activate();
        source.offer(1, pcm(11));
        source.offer(1, pcm(22));
        scheduler.runOne();
        assertThat(source.input().isEmpty()).isFalse();

        source.advanceGeneration(2);
        assertThat(source.input().isEmpty()).isTrue();
        assertThat(source.offer(1, pcm(33))).isFalse();
        assertThat(source.offer(2, pcm(44))).isTrue();
        assertThat(scheduler.tasks).hasSize(1);
        scheduler.runOne();
        assertFrame(source, 44);
        assertThat(scheduler.tasks).isEmpty();
        assertThat(drops.get()).isZero();
    }

    @Test
    void modelCapacityPreservesTheHeadAndDoesNotConsumeTheAgentAllowance() {
        ManualScheduler scheduler = new ManualScheduler();
        AtomicInteger drops = new AtomicInteger();
        MediaCorePcmSource source = new MediaCorePcmSource(4, 1, scheduler, drops::incrementAndGet);
        source.activate();

        source.offer(1, pcm(11));
        assertThat(source.offerModelAudio(1, pcm(22), null)).isTrue();
        assertThat(source.offer(1, pcm(33))).isTrue();
        for (int index = 1; index < MediaCorePcmSource.MODEL_QUEUE_FRAMES; index++) {
            assertThat(source.offerModelAudio(1, pcm(44), null)).isTrue();
        }
        assertThat(source.offerModelAudio(1, pcm(55), null)).isFalse();
        assertThat(source.hasQueuedModelAudio(1)).isTrue();
        assertThat(drops).hasValue(1);

        scheduler.runOne();
        assertFrame(source, 22);
        scheduler.runOne();
        assertFrame(source, 33);
        scheduler.runOne();
        assertFrame(source, 44);
        source.advanceGeneration(2);
        assertThat(source.hasQueuedModelAudio(1)).isFalse();
        assertThat(source.hasQueuedModelAudio(2)).isFalse();
        assertThat(source.offerModelAudio(1, pcm(66), null)).isFalse();
        assertThat(source.offerModelAudio(2, pcm(77), null)).isTrue();
        scheduler.runOne();
        assertFrame(source, 77);
        assertThat(scheduler.tasks).isEmpty();
    }

    @Test
    void retiredTaskCannotConsumeAudioAfterDeactivationAndRestart() {
        ManualScheduler scheduler = new ManualScheduler();
        AtomicInteger drops = new AtomicInteger();
        MediaCorePcmSource source = new MediaCorePcmSource(3, 2, scheduler, drops::incrementAndGet);
        source.activate();
        source.offer(1, pcm(11));
        Task old = scheduler.tasks.removeFirst();

        source.deactivate();
        assertThat(source.offer(1, pcm(22))).isFalse();
        source.activate();
        source.offer(1, pcm(33));
        source.offer(1, pcm(44));
        assertThat(source.offer(1, pcm(55))).isTrue();
        assertThat(drops.get()).isEqualTo(1);
        old.perform();
        assertThat(source.input().isEmpty()).isTrue();
        scheduler.runOne();
        assertFrame(source, 44);
        scheduler.runOne();
        assertFrame(source, 55);
        assertThat(scheduler.tasks).isEmpty();
    }

    @Test
    void webRtcKeepaliveDoesNotDelayOrQueueAheadOfSpeech() {
        ManualScheduler scheduler = new ManualScheduler();
        MediaCorePcmSource source = new MediaCorePcmSource(5, 2, scheduler, () -> {});
        source.activate();
        source.enableIdleKeepalive(true);
        for (int i = 0; i < 6; i++) {
            scheduler.nowMs = 20 * i;
            if (i == 0 || i == 4) source.offer(1, pcm(11));
            scheduler.runOne();
            assertFrame(source, i == 0 || i == 4 ? 11 : 0);
        }
        source.deactivate();
    }

    @Test
    void sendsSparseSilenceOnlyOnAnEnabledIdleCallAndLetsRealAudioTakePriority() {
        ManualScheduler scheduler = new ManualScheduler();
        MediaCorePcmSource source = new MediaCorePcmSource(5, 2, scheduler, () -> {});
        source.activate();
        assertThat(scheduler.tasks).isEmpty();
        source.enableIdleKeepalive();

        source.offer(1, pcm(11));
        source.offer(1, pcm(22));
        scheduler.runOne();
        assertFrame(source, 0);
        scheduler.nowMs = 20;
        scheduler.runOne();
        assertFrame(source, 0);
        assertThat(source.hasQueuedModelAudio(1)).isFalse();

        scheduler.nowMs = 40;
        scheduler.runOne();
        assertFrame(source, 11);
        scheduler.nowMs = 60;
        scheduler.runOne();
        assertFrame(source, 22);
        scheduler.runOne();
        assertThat(source.input().isEmpty()).isTrue();

        source.advanceGeneration(2);
        scheduler.nowMs = 310;
        scheduler.runOne();
        assertFrame(source, 0);
        source.deactivate();
        scheduler.runOne();
        assertThat(scheduler.tasks).isEmpty();
    }

    private static byte[] pcm(int marker) {
        byte[] bytes = new byte[MediaCorePcmSource.FRAME_BYTES];
        bytes[0] = (byte) marker;
        return bytes;
    }

    private static void assertFrame(MediaCorePcmSource source, int marker) {
        Frame actual = source.input().poll();
        assertThat(actual).isNotNull();
        try {
            assertThat(actual.getData()).isEqualTo(pcm(marker));
        } finally {
            actual.recycle();
        }
    }

    private static final class ManualScheduler extends PriorityQueueScheduler {
        private final ArrayDeque<Task> tasks = new ArrayDeque<>();
        private long nowMs;

        private ManualScheduler() {
            setClock(new WallClock() {
                @Override
                public long getTime() {
                    return nowMs * 1_000_000;
                }
            });
        }

        @Override
        public void submit(Task task, Integer queue) {
            assertThat(queue).isEqualTo(PriorityQueueScheduler.INPUT_QUEUE);
            tasks.addLast(task);
        }

        private void runOne() {
            tasks.removeFirst().run();
        }
    }
}
