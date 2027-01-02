package com.remond.speechgateway.service;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.provider.SpeechBackend;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiveControlTest {
    @TempDir Path storage;

    @ParameterizedTest @EnumSource(GatewaySession.Direction.class)
    void mutedLegRejectsAgentAndUnmutingAllowsOnlyNewAudio(GatewaySession.Direction direction) throws Exception {
        try (var f = new ControlCalls(storage)) {
            var s = f.open("muted", SpeechBackend.IDLE);
            var agent = mock(AgentMediaConnection.class);
            s.mute(0, 1, direction, true);
            assertThat(s.attach(agent)).isFalse();
            verifyNoInteractions(agent);
            assertThatThrownBy(() -> s.acceptAgentAudio(agent, audio(s.generation())))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(f.ports.get(s.id()).offered).isZero();
            s.mute(s.controls().revision(), s.generation(), direction, false);
            assertThat(s.attach(agent)).isTrue();
            assertThatThrownBy(() -> s.mute(s.controls().revision(), s.generation(), direction, true))
                    .isInstanceOf(IllegalStateException.class);
            s.acceptAgentAudio(agent, audio(s.generation()));
            assertThat(f.ports.get(s.id()).offered).isOne();
        }
    }

    private static AudioFrame audio(long gen) {
        return new AudioFrame(AudioFrame.TYPE_OUTPUT_AUDIO, gen, 1, 1, 16000, new byte[640]);
    }

    private static class Voice implements SpeechBackend {
        @Override public void accept(long generation, PcmPacket packet) {}
        @Override public void interrupt(long generation) {}
        @Override public void close() {}
    }

    @Test void slowMetricsCannotStarveAnotherCallAndRepeatedReadsCoalesce() throws Exception {
        var entered = new CountDownLatch(1);
        var allow = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var sent = new CountDownLatch(1);
        var blocked = new Voice() {
            @Override public Map<String,Long> acousticMetrics() {
                attempts.incrementAndGet();
                entered.countDown();
                try { allow.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                return Map.of("probe", 1L);
            }
        };
        try (var f = new ControlCalls(storage); var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            f.ports.put("player", new ControlledMediaPort() {
                @Override public boolean offerPcm(long gen, byte[] pcm) { sent.countDown(); return true; }
            });
            var player = f.open("player", SpeechBackend.IDLE);
            f.open("slow", blocked);
            var play = f.command(player, "play");
            try {
                var query = readers.submit(f.desk::lines);
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                var result = readers.submit(() -> f.desk.execute(play));
                assertThat(result.get(900, TimeUnit.MILLISECONDS).state()).isEqualTo("queued");
                assertThat(sent.await(900, TimeUnit.MILLISECONDS)).isTrue();
                assertThat(query.get(900, TimeUnit.MILLISECONDS)).hasSize(2);
                for (int i=0;i<3;i++) assertThat(f.desk.lines()).hasSize(2);
                assertThat(attempts).hasValue(1);
            } finally { allow.countDown(); }
        }
    }

    @Test void oneMissingAcousticReadingDoesNotHideBothLinesOrDiscardLastSuccess() throws Exception {
        var counter = new AtomicInteger();
        var flaky = new Voice() {
            @Override public Map<String,Long> acousticMetrics() {
                if (counter.getAndIncrement() == 0) return Map.of("frames", 8L);
                throw new IllegalStateException("not available");
            }
        };
        try (var f = new ControlCalls(storage)) {
            var caller = f.open("probe", flaky);
            f.open("other", SpeechBackend.IDLE);
            assertThat(f.desk.lines()).hasSize(2);
            var rows = f.desk.lines();
            assertThat(rows).hasSize(2);
            var row = rows.stream().filter(r -> r.callId().equals(caller.trace().rootId())).findFirst().orElseThrow();
            assertThat(row.audioStatus()).isEqualTo("ok");
            assertThat(row.acousticStatus()).isEqualTo("failed");
            assertThat(row.acousticAt()).isPositive();
            assertThat(row.acoustic()).containsEntry("frames", 8L);
        }
    }
}
