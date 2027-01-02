package com.remond.speechgateway.operations;

import com.remond.speechgateway.service.GatewaySession;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class LineSamplingTest {
    private static GatewaySession line() {
        var session = mock(GatewaySession.class);
        when(session.isActive()).thenReturn(true);
        when(session.id()).thenReturn("reused");
        when(session.trace()).thenReturn(TraceHub.Leg.OFF);
        when(session.receivedRtpPackets()).thenReturn(12L);
        when(session.audioMetrics()).thenReturn(Map.of("frames", 8L));
        return session;
    }

    @Test void fullQueueRejectsOnlyThatSourceAndCloseInterruptsWorker() throws Exception {
        var slow = line();
        var queued = line();
        var busy = line();
        var entered = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        when(slow.acousticMetrics()).thenAnswer(call -> {
            entered.countDown();
            try { new CountDownLatch(1).await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { exited.countDown(); Thread.currentThread().interrupt(); }
            return Map.of();
        });
        try (var sampler = new LineSampling(1, 1)) {
            sampler.read(List.of(slow));
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            sampler.read(List.of(queued));
            var row = sampler.read(List.of(busy)).getFirst();
            assertThat(row.acoustic().read().status()).isEqualTo("busy");
            assertThat(row.acoustic().read().at()).isZero();
            assertThat(row.audio().read().received()).isEqualTo(12);
            verify(busy, never()).acousticMetrics();
        }
        assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
        verify(queued, never()).acousticMetrics();
    }

    @Test void lateSampleCannotMoveToNewSessionAndMediaFailureDoesNotMaskAcoustics() throws Exception {
        var old = line();
        var replacement = line();
        var entered = new CountDownLatch(1);
        var allow = new CountDownLatch(1);
        when(old.acousticMetrics()).thenAnswer(call -> {
            entered.countDown();
            allow.await(4, TimeUnit.SECONDS);
            return Map.of("old", 1L);
        });
        when(replacement.acousticMetrics()).thenReturn(Map.of("new", 2L));
        try (var sampler = new LineSampling(1, 2)) {
            sampler.read(List.of(old));
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            when(old.isActive()).thenReturn(false);
            allow.countDown();
            var first = sampler.read(List.of(replacement)).getFirst();
            var audio = first.audio().read();
            assertThat(audio.status()).isEqualTo("ok");
            doThrow(new IllegalStateException()).when(replacement).receivedRtpPackets();
            var next = sampler.read(List.of(replacement)).getFirst();
            assertThat(next.audio().read()).isEqualTo(audio.status("failed"));
            assertThat(next.acoustic().read().values()).containsExactlyEntriesOf(Map.of("new", 2L));
        } finally { allow.countDown(); }
    }
}
