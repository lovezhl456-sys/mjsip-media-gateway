package com.remond.speechgateway.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.media.DtmfPacket;
import com.remond.speechgateway.media.MediaRuntimePort;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.MediaSessionSpec;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.AsrProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class SpeechPipelineTest {

    @Test
    void providerOpenFailureRollsBackProvidersAndMediaSession() throws Exception {
        AtomicInteger providerCloseCount = new AtomicInteger();
        AsrProvider failing = new AsrProvider() {
            @Override
            public void open(String sessionId, int sampleRate) {
                throw new IllegalStateException("SDK unavailable");
            }

            @Override
            public void accept(String sessionId, long generation, PcmPacket packet) {
            }

            @Override
            public void close(String sessionId) {
                providerCloseCount.incrementAndGet();
            }
        };
        FakeMediaSession media = new FakeMediaSession();
        MediaRuntimePort runtime = ignored -> media;
        SessionManager manager = new SessionManager(
                runtime,
                new SpeechPipeline(List.of(failing), List.of(), List.of()),
                defaultProperties(),
                new SimpleMeterRegistry());

        try {
            assertThatThrownBy(() -> manager.create(new SessionCreateCommand(
                    "failed", "call", "127.0.0.1:31000", Codec.PCMU, 16_000, "v=0\r\n")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("SDK unavailable");
            assertThat(media.closed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(providerCloseCount).hasValue(1);
            assertThat(media.closeCount).isEqualTo(1);
            assertThat(manager.list(null)).isEmpty();
        } finally {
            manager.stop();
        }
    }

    @Test
    void oneProviderAudioFailureDoesNotBlockTheOthers() {
        AtomicInteger accepted = new AtomicInteger();
        AsrProvider failing = (sessionId, generation, packet) -> {
            throw new IllegalStateException("transient SDK failure");
        };
        AsrProvider healthy = (sessionId, generation, packet) -> accepted.incrementAndGet();
        SpeechPipeline pipeline = new SpeechPipeline(List.of(failing, healthy), List.of(), List.of());

        pipeline.onSessionStarted("session", 8000);
        try {
            pipeline.onAudio("session", 1, new PcmPacket(new byte[320], 8_000, 1));
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(accepted).hasValue(1));
        } finally {
            pipeline.onSessionClosed("session");
        }
    }

    @Test
    void rejectsNonUrlSafeSessionIdBeforeOpeningMedia() {
        AtomicInteger mediaOpenCount = new AtomicInteger();
        MediaRuntimePort runtime = ignored -> {
            mediaOpenCount.incrementAndGet();
            return new FakeMediaSession();
        };
        SessionManager manager = new SessionManager(
                runtime,
                new SpeechPipeline(List.of(), List.of(), List.of()),
                defaultProperties(),
                new SimpleMeterRegistry());

        for (String invalidId : List.of("a/b", "a b", "a#b", "a%b", ".hidden")) {
            assertThatThrownBy(() -> manager.create(new SessionCreateCommand(
                    invalidId, "call-" + invalidId, "127.0.0.1:31000", Codec.PCMU, 16_000, "v=0\r\n")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("session id");
        }
        assertThat(mediaOpenCount).hasValue(0);
    }

    private static GatewayProperties defaultProperties() {
        return new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 42_000, 42_002, 50, 30),
                new GatewayProperties.Agent(16_000, 2_000));
    }

    private static final class FakeMediaSession implements MediaSessionPort {
        private int closeCount;
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void dispatchSipAnswer(Runnable callback) {
            callback.run();
        }

        @Override
        public String localRtpAddress() {
            return "127.0.0.1:42000";
        }

        @Override
        public String sdpAnswer() {
            return "v=0\r\n";
        }

        @Override
        public long receivedRtpPackets() {
            return 0;
        }

        @Override
        public void setPcmListener(Consumer<PcmPacket> listener) {
        }

        @Override
        public void setDtmfListener(Consumer<DtmfPacket> listener) {
        }

        @Override
        public boolean offerPcm(long generation, byte[] pcm8kFrame) {
            return true;
        }

        @Override
        public void advanceGeneration(long generation) {
        }

        @Override
        public void close() {
            closeCount++;
            closed.countDown();
        }
    }
}
