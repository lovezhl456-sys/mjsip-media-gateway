package com.remond.speechgateway.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.DtmfPacket;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.ControlEvent;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.protocol.SessionStartedEvent;
import com.remond.speechgateway.provider.AsrProvider;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.voice.trace.VoiceTrace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class GatewaySessionTest {
    @Test
    void idleUplinkRecoveryOnlyFollowsAnOptedInDirectTelephone() {
        for (String mode : List.of("direct", "different", "peer", "denoised", "disabled")) {
            var input = mock(SpeechBackend.MeasuredInput.class, CALLS_REAL_METHODS);
            when(input.acceptsIdleBurst()).thenReturn(!mode.equals("disabled"));
            when(input.status()).thenReturn(SpeechStatus.READY);
            var media = new FakeMediaSession();
            var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
                @Override
                public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output target) {
                    return input;
                }
            };
            var meters = new SimpleMeterRegistry();
            var session = new GatewaySession("probe", "id", "127.0.0.1:31000", Codec.PCMA, 8000, 32000,
                    media, pipeline, null, mode.equals("different") ? "9990" : "9989",
                    meters.counter("late"), meters.counter("drops"), VoiceTrace.NOOP, mode.equals("denoised"),
                    mode.equals("peer") ? target -> input : null);
            try {
                if (!mode.equals("direct")) {
                    assertThat(media.idleAllowed).as(mode).isNull();
                    continue;
                }
                assertThat(media.idleAllowed.getAsBoolean()).isTrue();
                session.hold();
                assertThat(media.idleAllowed.getAsBoolean()).isFalse();
                session.resume();
                assertThat(media.idleAllowed.getAsBoolean()).isTrue();
                var agent = new RecordingConnection();
                assertThat(session.attach(agent)).isTrue();
                assertThat(media.idleAllowed.getAsBoolean()).isFalse();
                session.detach(agent);
                assertThat(media.idleAllowed.getAsBoolean()).isTrue();
            } finally {
                session.close();
                meters.close();
            }
            assertThat(media.idleAllowed.getAsBoolean()).isFalse();
        }
    }

    @Test
    void holdAndBridgeCutOldFramesAndNeverFeedAgentOrAi() {
        var seen = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var pipeline = new SpeechPipeline(List.of((id, generation, packet) ->
                seen.add((int) packet.pcm16le()[0])), List.of(), List.of());
        Fixture a = fixture(8000, pipeline);
        Fixture b = fixture(8000, pipeline, "session-2");
        var old = markedPcm(1, System.nanoTime());
        a.session.hold();
        assertThat(a.session.attach(new RecordingConnection())).isFalse();
        assertThatThrownBy(() -> a.session.interrupt(0, "external")).isInstanceOf(PlaybackControlConflictException.class);
        a.media.pcmListener.accept(markedPcm(2, System.nanoTime()));
        b.session.hold();
        a.session.bridgeTo(b.session);
        a.media.pcmListener.accept(markedPcm(3, System.nanoTime()));
        b.session.bridgeTo(a.session);
        a.media.pcmListener.accept(old);
        a.media.pcmListener.accept(markedPcm(4, System.nanoTime()));
        assertThat(b.media.offeredFrames).extracting(frame -> (int) frame[0]).containsExactly(4);
        a.session.resume();
        b.media.pcmListener.accept(markedPcm(5, System.nanoTime()));
        a.media.pcmListener.accept(old);
        a.media.pcmListener.accept(markedPcm(6, System.nanoTime()));
        assertThat(a.media.offeredFrames).isEmpty();
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(seen).containsExactly(6));
        assertThat(a.session.generation()).isEqualTo(3);
        assertThat(a.media.inputCuts).isEqualTo(3); // 保持、接通、返回各一次。
        assertThat(b.media.inputCuts).isEqualTo(2);
        a.session.close();
        b.session.close();
    }


    @Test
    void externalCutsDiscardOlderQueuedInputAndInternalPlaybackAdvanceDoesNot() {
        var received = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var backend = mock(SpeechBackend.class, CALLS_REAL_METHODS);
        var output = new AtomicReference<SpeechBackend.Output>();
        var pipeline = new SpeechPipeline(List.of((id, generation, packet) ->
                received.add((int) packet.pcm16le()[0])), List.of(), List.of()) {
            @Override
            public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output target) {
                output.set(target);
                return backend;
            }
        };
        Fixture fixture = fixture(8000, pipeline);
        var agent = new RecordingConnection();
        assertThat(fixture.session.attach(agent)).isTrue();
        long firstCapture = System.nanoTime() - 1;
        assertThatThrownBy(() -> fixture.session.interrupt(3, "invalid")).isInstanceOf(IllegalArgumentException.class);
        fixture.media.pcmListener.accept(markedPcm(10, firstCapture));
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(received).containsExactly(10));

        PcmPacket old = markedPcm(11, System.nanoTime() - 1);
        assertThat(fixture.session.interrupt(0, "rest")).isEqualTo(2);
        fixture.media.pcmListener.accept(old);
        PcmPacket between = markedPcm(12, System.nanoTime() - 1);
        assertThat(fixture.session.interruptFromAgent(agent, 0, "websocket")).isEqualTo(3);
        fixture.media.pcmListener.accept(between);

        fixture.media.pcmListener.accept(markedPcm(22, System.nanoTime()));
        PcmPacket continuous = markedPcm(33, System.nanoTime());
        assertThat(output.get().interruptIfCurrent(3, "playback handoff")).isEqualTo(4);
        fixture.media.pcmListener.accept(continuous);

        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(received).containsExactly(10, 22, 33));
        assertThat(fixture.media.inputCuts).isEqualTo(2); // 仅外部打断清上行。
        assertThat(agent.deliveryOrder).containsExactly("control:session_started:1", "audio:1",
                "control:generation_changed:2", "control:generation_changed:3", "audio:3",
                "control:generation_changed:4", "audio:4");
        assertThat(agent.audio).extracting(frame -> (int) frame.payload()[0]).containsExactly(10, 22, 33);
        verify(backend).interrupt(2);
        verify(backend).interrupt(3);
        verify(backend).interrupt(4);
        fixture.session.close();
    }

    private static PcmPacket markedPcm(int marker, long capturedAt) {
        byte[] audio = new byte[320];
        audio[0] = (byte) marker;
        return new PcmPacket(audio, 8000, capturedAt);
    }

    @Test
    void interruptAdvancesGenerationAndRejectsStaleAudio() {
        Fixture fixture = fixture(16_000);
        RecordingConnection connection = new RecordingConnection();
        assertThat(fixture.session.attach(connection)).isTrue();
        assertThat(connection.controls).containsExactly(new SessionStartedEvent("session-1", 1));

        fixture.session.acceptAgentAudio(connection, outputFrame(1, 16_000, new byte[640]));
        assertThat(fixture.media.offeredFrames).hasSize(1);
        assertThat(fixture.media.offeredFrames.get(0)).hasSize(320);

        long next = fixture.session.interrupt(0, "barge-in");
        assertThat(next).isEqualTo(2);
        assertThat(fixture.media.advancedGenerations).containsExactly(2L);
        assertThat(connection.controls.get(1))
                .isEqualTo(new GenerationChangedEvent("session-1", 2, "barge-in"));

        assertThatThrownBy(() -> fixture.session.acceptAgentAudio(connection, outputFrame(1, 16_000, new byte[640])))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("generation");
        assertThat(fixture.media.offeredFrames).hasSize(1);
    }

    @Test
    void onlyCurrentAgentCanSendAudioAndInterrupt() {
        Fixture fixture = fixture(8_000);
        RecordingConnection first = new RecordingConnection();
        RecordingConnection second = new RecordingConnection();
        AudioFrame audio = outputFrame(1, 8_000, new byte[320]);

        assertThat(fixture.session.snapshot().speechStatus()).isEqualTo(SpeechStatus.WAITING_AGENT);
        assertThat(fixture.session.attach(first)).isTrue();
        assertThat(fixture.session.snapshot().speechStatus()).isEqualTo(SpeechStatus.READY);
        assertThat(fixture.session.attach(second)).isFalse();
        assertThatThrownBy(() -> fixture.session.acceptAgentAudio(second, audio)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.session.interruptFromAgent(second, 0, "rejected"))
                .isInstanceOf(IllegalStateException.class);

        fixture.session.detach(first);
        assertThat(fixture.session.snapshot().speechStatus()).isEqualTo(SpeechStatus.WAITING_AGENT);
        assertThat(fixture.session.attach(second)).isTrue();
        fixture.session.detach(first);
        assertThatThrownBy(() -> fixture.session.acceptAgentAudio(first, audio)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.session.interruptFromAgent(first, 0, "disconnected"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(fixture.media.offeredFrames).isEmpty();
        assertThat(fixture.session.generation()).isEqualTo(1);

        fixture.session.acceptAgentAudio(second, audio);
        assertThat(fixture.media.offeredFrames).hasSize(1);
        assertThat(fixture.session.interruptFromAgent(second, 0, "connected")).isEqualTo(2);
    }

    @Test
    void unsupportedExternalInterruptLeavesGenerationAndMediaQueueIntact() {
        var backend = mock(SpeechBackend.class, CALLS_REAL_METHODS);
        when(backend.externalInterruptConflict()).thenReturn("live_interrupt_unsupported");
        SpeechPipeline pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override
            public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output output) {
                return backend;
            }
        };
        Fixture fixture = fixture(8_000, pipeline);
        RecordingConnection agent = new RecordingConnection();
        fixture.session.attach(agent);
        fixture.session.acceptAgentAudio(agent, outputFrame(1, 8_000, new byte[320]));

        assertThatThrownBy(() -> fixture.session.interrupt(0, "manual"))
                .isInstanceOf(PlaybackControlConflictException.class).hasMessage("live_interrupt_unsupported");
        assertThatThrownBy(() -> fixture.session.interruptFromAgent(agent, 0, "manual"))
                .isInstanceOf(PlaybackControlConflictException.class).hasMessage("live_interrupt_unsupported");
        assertThat(fixture.session.generation()).isEqualTo(1);
        assertThat(fixture.media.advancedGenerations).isEmpty();
        assertThat(fixture.media.offeredFrames).hasSize(1);
        assertThat(agent.controls).containsExactly(new SessionStartedEvent("session-1", 1));
    }

    @Test
    void reconnectDoesNotCombineTheFormerAgentPartialFrameWithFreshAudio() {
        Fixture fixture = fixture(8_000);
        RecordingConnection former = new RecordingConnection();
        RecordingConnection fresh = new RecordingConnection();
        fixture.session.attach(former);
        byte[] unfinished = new byte[160];
        Arrays.fill(unfinished, (byte) 17);
        fixture.session.acceptAgentAudio(former, outputFrame(1, 8_000, unfinished));
        assertThat(fixture.media.offeredFrames).isEmpty();

        fixture.session.detach(former);
        assertThat(fixture.session.attach(fresh)).isTrue();
        fixture.session.acceptAgentAudio(fresh, outputFrame(1, 8_000, new byte[320]));
        assertThat(fixture.media.offeredFrames).hasSize(1);
        assertThat(fixture.media.offeredFrames.get(0)).isEqualTo(new byte[320]);
    }

    @Test
    void agentAudioIsFramedBeforeResamplingAcrossOddSampleBoundaries() {
        Fixture fixture = fixture(16_000);
        RecordingConnection agent = new RecordingConnection();
        fixture.session.attach(agent);
        byte[] audio = new byte[640];
        audio[1] = 1;
        audio[3] = -1;
        fixture.session.acceptAgentAudio(agent, outputFrame(1, 16_000, Arrays.copyOf(audio, 2)));
        fixture.session.acceptAgentAudio(agent, outputFrame(1, 16_000, Arrays.copyOfRange(audio, 2, audio.length)));
        assertThat(fixture.media.offeredFrames).hasSize(1);
        Fixture intact = fixture(16_000);
        RecordingConnection other = new RecordingConnection();
        intact.session.attach(other);
        intact.session.acceptAgentAudio(other, outputFrame(1, 16_000, audio));
        // 两个相反样本不再被简单平均为零。必须与未切块的输入逐样本一致。
        assertThat(fixture.media.offeredFrames.get(0)).hasSize(320).isNotEqualTo(new byte[320])
                .isEqualTo(intact.media.offeredFrames.get(0));
    }

    @Test
    void maximumSizedAgentMessageStillFitsAfterAPartialFrame() {
        Fixture fixture = fixture(8_000);
        RecordingConnection agent = new RecordingConnection();
        fixture.session.attach(agent);
        fixture.session.acceptAgentAudio(agent, outputFrame(1, 8_000, new byte[2]));
        fixture.session.acceptAgentAudio(agent, outputFrame(1, 8_000, new byte[32000]));
        assertThat(fixture.media.offeredFrames).hasSize(100);
    }

    @Test
    void generationMustIncreaseExactlyOne() {
        Fixture fixture = fixture(8_000);

        assertThatThrownBy(() -> fixture.session.interrupt(3, "skip"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("严格递增 1");
        assertThat(fixture.session.generation()).isEqualTo(1);
    }

    @Test
    void telephonePcmIsUpsampledForAgentAndProviders() {
        Fixture fixture = fixture(16_000);
        RecordingConnection connection = new RecordingConnection();
        fixture.session.attach(connection);

        fixture.media.pcmListener.accept(new PcmPacket(new byte[320], 8_000, 1));

        assertThat(connection.audio).hasSize(1);
        assertThat(connection.audio.get(0).type()).isEqualTo(AudioFrame.TYPE_INPUT_AUDIO);
        assertThat(connection.audio.get(0).sampleRate()).isEqualTo(16_000);
        assertThat(connection.audio.get(0).payload()).hasSize(640);
    }

    @Test
    void agentTimestampsFollowTheCaptureClockWhenCallbacksCatchUp() {
        Fixture fixture = fixture(8_000);
        var agent = new RecordingConnection();
        fixture.session.attach(agent);
        long start = System.nanoTime() - 1_000_000_000L;
        for (int i = 0; i < 6; i++) {
            fixture.media.pcmListener.accept(new PcmPacket(new byte[320], 8000, start + i * 20_000_000L, i));
        }
        assertThat(agent.audio).hasSize(6);
        assertThat(agent.audio.get(5).timestampNs() - agent.audio.get(0).timestampNs()).isEqualTo(100_000_000L);
    }

    @Test
    void opensProvidersBeforeAttachingLiveMediaListeners() {
        AtomicBoolean providerOpened = new AtomicBoolean();
        AtomicBoolean listenerObservedOpenedProvider = new AtomicBoolean();
        AtomicBoolean providerAcceptedEarlyFrame = new AtomicBoolean();
        AsrProvider provider = new AsrProvider() {
            @Override
            public void open(String sessionId, int sampleRate) {
                providerOpened.set(true);
            }

            @Override
            public void accept(String sessionId, long generation, PcmPacket packet) {
                providerAcceptedEarlyFrame.set(true);
            }
        };
        FakeMediaSession media = new FakeMediaSession();
        media.pcmListenerSetAction = listener -> {
            listenerObservedOpenedProvider.set(providerOpened.get());
            listener.accept(new PcmPacket(new byte[320], 8_000, 1));
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        GatewaySession session = new GatewaySession(
                "session-init",
                "call-init",
                "127.0.0.1:31000",
                Codec.PCMU,
                16_000,
                32_000,
                media,
                new SpeechPipeline(List.of(provider), List.of(), List.of()),
                registry.counter("stale-init"),
                registry.counter("queue-init"));

        assertThat(listenerObservedOpenedProvider).isTrue();
        assertThat(providerAcceptedEarlyFrame).isFalse();
        assertThat(session.snapshot().state()).isEqualTo("active");
        session.close();
    }

    @Test
    void interruptDoesNotWaitForObserverButKeepsAgentDeliveryOrdered() throws Exception {
        CountDownLatch providerAcceptStarted = new CountDownLatch(1);
        CountDownLatch releaseProviderAccept = new CountDownLatch(1);
        AsrProvider provider = (sessionId, generation, packet) -> {
            providerAcceptStarted.countDown();
            awaitUninterruptibly(releaseProviderAccept);
        };
        FakeMediaSession media = new FakeMediaSession();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewaySession session = new GatewaySession(
                "session-order",
                "call-order",
                "127.0.0.1:31000",
                Codec.PCMU,
                8_000,
                16_000,
                media,
                new SpeechPipeline(List.of(provider), List.of(), List.of()),
                registry.counter("stale-order"),
                registry.counter("queue-order"));
        RecordingConnection connection = new RecordingConnection();
        session.attach(connection);

        Thread input = new Thread(() -> media.pcmListener.accept(new PcmPacket(new byte[320], 8_000, 1)));
        AtomicBoolean interruptReturned = new AtomicBoolean();
        Thread interrupt = new Thread(() -> {
            session.interrupt(0, "barge-in");
            interruptReturned.set(true);
        });
        input.setDaemon(true);
        interrupt.setDaemon(true);

        input.start();
        assertThat(providerAcceptStarted.await(2, TimeUnit.SECONDS)).isTrue();
        interrupt.start();
        try {
            interrupt.join(1_000);
            assertThat(interruptReturned).isTrue();
            assertThat(session.generation()).isEqualTo(2);
        } finally {
            releaseProviderAccept.countDown();
        }

        input.join(2_000);
        interrupt.join(2_000);
        assertThat(input.isAlive()).isFalse();
        assertThat(interrupt.isAlive()).isFalse();
        assertThat(connection.deliveryOrder).containsExactly(
                "control:session_started:1",
                "audio:1",
                "control:generation_changed:2");
        session.close();
    }

    @Test
    void closeIsIdempotentAndClosesAttachedConnection() {
        Fixture fixture = fixture(8_000);
        RecordingConnection connection = new RecordingConnection();
        fixture.session.attach(connection);

        fixture.session.close();
        fixture.session.close();

        assertThat(fixture.media.closeCount).isEqualTo(1);
        assertThat(connection.closeReasons).containsExactly("session closed");
        assertThat(fixture.session.snapshot().state()).isEqualTo("closed");
    }

    @Test
    void mediaStillClosesWhenAttachedConnectionCloseFails() {
        Fixture fixture = fixture(8_000);
        AgentMediaConnection connection = new AgentMediaConnection() {
            @Override
            public void sendAudio(AudioFrame frame) {
            }

            @Override
            public void sendControl(ControlEvent event) {
            }

            @Override
            public void close(String reason) {
                throw new IllegalStateException("agent close failed");
            }
        };
        fixture.session.attach(connection);

        Throwable closeFailure = org.assertj.core.api.Assertions.catchThrowable(fixture.session::close);
        assertThat(closeFailure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent close failed");

        assertThat(fixture.media.closeCount).isEqualTo(1);
        assertThat(fixture.session.snapshot().state()).isEqualTo("closed");
        assertThatThrownBy(fixture.session::close).isSameAs(closeFailure);
        assertThat(fixture.media.closeCount).isEqualTo(1);
    }

    @Test
    void concurrentCloseWaitsAndObservesTheSameFailure() throws Exception {
        Fixture fixture = fixture(8_000);
        CountDownLatch mediaCloseStarted = new CountDownLatch(1);
        CountDownLatch releaseMediaClose = new CountDownLatch(1);
        IllegalStateException failure = new IllegalStateException("media close failed");
        fixture.media.closeAction = () -> {
            mediaCloseStarted.countDown();
            awaitUninterruptibly(releaseMediaClose);
            throw failure;
        };

        AtomicReference<Throwable> firstObserved = new AtomicReference<>();
        AtomicReference<Throwable> secondObserved = new AtomicReference<>();
        AtomicBoolean secondReturned = new AtomicBoolean();
        Thread firstCloser = new Thread(() -> firstObserved.set(catchCloseFailure(fixture.session)));
        Thread secondCloser = new Thread(() -> {
            secondObserved.set(catchCloseFailure(fixture.session));
            secondReturned.set(true);
        });
        firstCloser.setDaemon(true);
        secondCloser.setDaemon(true);

        firstCloser.start();
        assertThat(mediaCloseStarted.await(2, TimeUnit.SECONDS)).isTrue();
        secondCloser.start();
        try {
            Thread.sleep(100);
            assertThat(secondReturned).isFalse();
        } finally {
            releaseMediaClose.countDown();
        }

        firstCloser.join(2_000);
        secondCloser.join(2_000);
        assertThat(firstCloser.isAlive()).isFalse();
        assertThat(secondCloser.isAlive()).isFalse();
        assertThat(firstObserved.get()).isSameAs(failure);
        assertThat(secondObserved.get()).isSameAs(failure);
        assertThat(fixture.media.closeCount).isEqualTo(1);
    }

    @Test
    void mediaClosedAndLiveQueueRejectionHaveDifferentAdmissions() {
        var output = new AtomicReference<SpeechBackend.Output>();
        var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override
            public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output target) {
                output.set(target);
                return SpeechBackend.IDLE;
            }
        };
        Fixture fixture = fixture(8000, pipeline);
        var pcm = new byte[320];
        var out = output.get();
        var sent = new AtomicBoolean();
        assertThat(out.admitModelAudio(1, pcm, 8000, null)).isEqualTo(SpeechBackend.FrameAdmission.QUEUED);
        assertThat(out.admitModelAudio(2, pcm, 8000, null)).isEqualTo(SpeechBackend.FrameAdmission.REJECTED);
        fixture.media.refuse = true;
        assertThat(out.admitModelAudio(1, pcm, 8000, () -> sent.set(true))).isEqualTo(SpeechBackend.FrameAdmission.REJECTED);
        fixture.media.refuse = false;
        fixture.media.closeAction = () -> {
            assertThat(out.admitModelAudio(1, pcm, 8000, () -> sent.set(true))).isEqualTo(SpeechBackend.FrameAdmission.CLOSED);
            assertThat(out.offerModelAudio(1, pcm, 8000, null)).isFalse();
            assertThat(out.offerPlaybackCue(1, pcm, 8000, null)).isFalse();
        };
        fixture.session.close();
        assertThat(fixture.media.offeredFrames).hasSize(1);
        assertThat(sent).isFalse();
    }

    private static Fixture fixture(int modelSampleRate) {
        return fixture(modelSampleRate, new SpeechPipeline(List.of(), List.of(), List.of()));
    }

    private static Fixture fixture(int modelSampleRate, SpeechPipeline pipeline) {
        return fixture(modelSampleRate, pipeline, "session-1");
    }

    private static Fixture fixture(int modelSampleRate, SpeechPipeline pipeline, String id) {
        FakeMediaSession media = new FakeMediaSession();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewaySession session = new GatewaySession(
                id,
                "call-1",
                "127.0.0.1:31000",
                Codec.PCMU,
                modelSampleRate,
                32_000,
                media,
                pipeline,
                registry.counter("stale"),
                registry.counter("queue"));
        return new Fixture(session, media);
    }

    private static AudioFrame outputFrame(long generation, int sampleRate, byte[] payload) {
        return new AudioFrame(AudioFrame.TYPE_OUTPUT_AUDIO, generation, 0, 1, sampleRate, payload);
    }

    private static Throwable catchCloseFailure(GatewaySession session) {
        try {
            session.close();
            return null;
        } catch (RuntimeException | Error error) {
            return error;
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record Fixture(GatewaySession session, FakeMediaSession media) {
    }

    private static final class FakeMediaSession implements MediaSessionPort {
        private final List<byte[]> offeredFrames = new ArrayList<>();
        private final List<Long> advancedGenerations = new ArrayList<>();
        private Consumer<PcmPacket> pcmListener = ignored -> { };
        private Consumer<DtmfPacket> dtmfListener = ignored -> { };
        private Consumer<Consumer<PcmPacket>> pcmListenerSetAction = ignored -> { };
        private Runnable closeAction = () -> { };
        private int closeCount;
        private int inputCuts;
        private BooleanSupplier idleAllowed;

        @Override public void enableIdleRecovery(BooleanSupplier enabled) { idleAllowed = enabled; }
        private boolean refuse;

        @Override public void discardQueuedUplink() { inputCuts++; }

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
            pcmListener = listener;
            pcmListenerSetAction.accept(listener);
        }

        @Override
        public void setDtmfListener(Consumer<DtmfPacket> listener) {
            dtmfListener = listener;
        }

        @Override
        public boolean offerPcm(long generation, byte[] pcm8kFrame) {
            if (refuse) return false;
            offeredFrames.add(pcm8kFrame.clone());
            return true;
        }

        @Override
        public void advanceGeneration(long generation) {
            advancedGenerations.add(generation);
        }

        @Override
        public void close() {
            closeCount++;
            closeAction.run();
        }
    }

    private static final class RecordingConnection implements AgentMediaConnection {
        private final List<AudioFrame> audio = new ArrayList<>();
        private final List<ControlEvent> controls = new ArrayList<>();
        private final List<String> closeReasons = new ArrayList<>();
        private final List<String> deliveryOrder = new ArrayList<>();

        @Override
        public void sendAudio(AudioFrame frame) {
            audio.add(frame);
            deliveryOrder.add("audio:" + frame.generation());
        }

        @Override
        public void sendControl(ControlEvent event) {
            controls.add(event);
            if (event instanceof SessionStartedEvent started) {
                deliveryOrder.add("control:session_started:" + started.generation());
            } else if (event instanceof GenerationChangedEvent changed) {
                deliveryOrder.add("control:generation_changed:" + changed.generation());
            }
        }

        @Override
        public void close(String reason) {
            closeReasons.add(reason);
        }
    }
}
