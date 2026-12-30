package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.restcomm.media.core.concurrent.ConcurrentCyclicFIFO;
import org.restcomm.media.core.network.deprecated.channel.MultiplexedChannel;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpTransmitter;
import org.restcomm.media.core.rtp.statistics.RtpStatistics;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import java.util.concurrent.ScheduledExecutorService;
import org.restcomm.media.core.scheduler.Task;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.format.AVProfile;
import org.restcomm.media.core.sdp.format.RTPFormats;
import org.restcomm.media.core.spi.dsp.Codec;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;
import org.springframework.test.util.ReflectionTestUtils;

class MediaCoreRtpIntegrationTest {

    @Test
    void asynchronousPeerErrorLeavesTheRegisteredTransportOpen() throws Exception {
        var transport = mock(DatagramChannel.class);
        when(transport.isOpen()).thenReturn(true);
        when(transport.isConnected()).thenReturn(true);
        when(transport.receive(any(ByteBuffer.class))).thenThrow(new PortUnreachableException());
        var channel = new MultiplexedChannel();
        channel.open(transport);

        channel.receive();

        verify(transport, never()).disconnect();
        verify(transport, never()).close();
        assertThat(channel.isConnected()).isTrue();
    }

    @Test
    void lateBindingTelephoneReceivesAudioAndCanSendOnTheOriginalRtpPort() throws Exception {
        int local = findFreeUdpRange(43000, 48000, 4);
        int remote = findFreeUdpRange(53000, 58000, 2);
        var properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", local, local + 2, 20, 30),
                new GatewayProperties.Agent(8000, 2000));
        var registry = new SimpleMeterRegistry();
        try (var rtcp = new DatagramSocket(remote + 1)) {
            var runtime = new MediaCoreRuntime(properties, registry);
            runtime.start();
            try (var session = runtime.open(new MediaSessionSpec("late-peer", remoteOffer(remote, 0), 20))) {
                var earlySend = new CountDownLatch(1);
                assertThat(session.offerModelPcm(1, sineFrame(), earlySend::countDown)).isTrue();
                assertThat(earlySend.await(2, TimeUnit.SECONDS)).isTrue();
                // Leave the SDP destination unbound while the loopback ICMP error is delivered.
                Thread.sleep(300);
                try (var phone = new DatagramSocket(remote)) {
                    phone.setSoTimeout(1500);
                    session.enableIdleKeepalive();
                    assertThat(receiveAudioRtp(phone, 0).getPort()).isEqualTo(localRtpPort(session));
                    var incoming = new CountDownLatch(1);
                    session.setPcmListener(packet -> incoming.countDown());
                    for (int i = 0; i < 16; i++) {
                        byte[] packet = rtpPacket(0, i + 1, 160L * i, encode(0, sineFrame()));
                        phone.send(new DatagramPacket(packet, packet.length,
                                InetAddress.getLoopbackAddress(), localRtpPort(session)));
                        Thread.sleep(20);
                    }
                    assertThat(incoming.await(1, TimeUnit.SECONDS)).isTrue();
                }
            } finally {
                runtime.stop();
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void closesConnectedMediaTransportWithoutDisconnectingFirst() throws Exception {
        var transport = mock(DatagramChannel.class);
        var socket = mock(DatagramSocket.class);
        when(transport.isConnected()).thenReturn(true);
        when(transport.isOpen()).thenReturn(true);
        when(transport.socket()).thenReturn(socket);
        var channel = new MultiplexedChannel();
        channel.open(transport);

        channel.close();

        verify(transport, never()).disconnect();
        verify(socket).close();
        verify(transport).close();
    }

    @Test
    void allocatesRtpAfterMoreThanOneHundredOccupiedPorts() throws Exception {
        int base = findFreeUdpRange(23_800, 26_000, 224);
        int highest = base + 222;
        var localhost = InetAddress.getByName("127.0.0.1");
        var blocked = new ArrayList<DatagramSocket>();
        var media = new GatewayProperties.Media("127.0.0.1", "127.0.0.1", base, highest + 1, 20, 30);
        var runtime = new MediaCoreRuntime(new GatewayProperties(null, media, null), new SimpleMeterRegistry());
        try (var remote = new DatagramSocket(new InetSocketAddress(localhost, 0))) {
            for (int i = 0; i < 101; i++) {
                blocked.add(new DatagramSocket(new InetSocketAddress(localhost, highest - i * 2)));
            }
            runtime.start();
            try (var session = runtime.open(new MediaSessionSpec(
                    "dense-ports", remoteOffer(remote.getLocalPort(), 0) + "a=rtcp-mux\r\n", 20))) {
                assertThat(localRtpPort(session)).isBetween(base, highest - 202);
            }
        } finally {
            try {
                runtime.stop();
            } finally {
                blocked.forEach(DatagramSocket::close);
            }
        }
    }

    @Test
    void muxUsesOnlyOneSelectorRegistrationAndRuntimeReleasesPortsOnStop() throws Exception {
        int localBase = findFreeUdpRange(42_000, 43_000, 4);
        int remoteBase = findFreeUdpRange(62_000, 64_000, 2);
        var media = new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30);
        var registry = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(new GatewayProperties(null, media, null), registry);
        try (var remote = new DatagramSocket(remoteBase)) {
            for (int i = 0; i < 20; i++) {
                runtime.start();
                int port;
                try {
                    var session = runtime.open(new MediaSessionSpec(
                            "mux", remoteOffer(remote.getLocalPort(), 0) + "a=rtcp-mux\r\n", 20));
                    port = localRtpPort(session);
                    assertThat(registrations(registry, "RTP")).isEqualTo(1);
                    assertThat(registrations(registry, "RTCP")).isZero();
                } finally {
                    runtime.stop();
                }
                assertThat(registrations(registry, "RTP")).isZero();
                assertThat(runtime.shards()).isEmpty();
                try (var rebound = new DatagramSocket(port)) {
                    assertThat(rebound.isBound()).isTrue();
                }
            }
        } finally {
            registry.close();
        }
    }

    private static double registrations(SimpleMeterRegistry registry, String kind) {
        return registry.find("speech.gateway.media.udp.registrations").tag("kind", kind).gauges().stream()
                .mapToDouble(gauge -> gauge.value()).sum();
    }

    @Test
    void allocatesBothPortsFromMinimalTwoCandidatePool() throws Exception {
        int localBase = findFreeUdpRange(42_000, 43_000, 4);
        int remoteBase = findFreeUdpRange(62_000, 64_000, 2);
        try (DatagramSocket remoteRtp = new DatagramSocket(remoteBase);
                DatagramSocket remoteRtcp = new DatagramSocket(remoteBase + 1)) {
            GatewayProperties properties = new GatewayProperties(
                    new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                    new GatewayProperties.Media(
                            "127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                    new GatewayProperties.Agent(8_000, 2_000));
            MediaCoreRuntime runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
            MediaSessionPort first = null;
            MediaSessionPort second = null;
            runtime.start();
            try {
                first = runtime.open(new MediaSessionSpec(
                        "port-pool-first", remoteOffer(remoteBase, 0), 10));
                second = runtime.open(new MediaSessionSpec(
                        "port-pool-second", remoteOffer(remoteBase, 0), 10));

                int firstPort = localRtpPort(first);
                int secondPort = localRtpPort(second);
                assertThat(firstPort).isIn(localBase, localBase + 2);
                assertThat(secondPort).isIn(localBase, localBase + 2);
                assertThat(secondPort).isNotEqualTo(firstPort);
            } finally {
                CleanupAccumulator cleanup = new CleanupAccumulator();
                if (second != null) {
                    MediaSessionPort session = second;
                    cleanup.attempt(session::close);
                }
                if (first != null) {
                    MediaSessionPort session = first;
                    cleanup.attempt(session::close);
                }
                cleanup.attempt(runtime::stop);
                cleanup.rethrowIfFailed();
            }
        }
    }

    @Test
    void detectsRfc2833DtmfFromNegotiatedTelephoneEventPayload() throws Exception {
        int localBase = findFreeUdpRange(48_000, 52_000, 4);
        int remoteBase = findFreeUdpRange(58_000, 62_000, 2);
        try (DatagramSocket remoteRtp = new DatagramSocket(remoteBase);
                DatagramSocket remoteRtcp = new DatagramSocket(remoteBase + 1)) {
            GatewayProperties properties = new GatewayProperties(
                    new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                    new GatewayProperties.Media(
                            "127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                    new GatewayProperties.Agent(8_000, 2_000));
            MediaCoreRuntime runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
            MediaSessionPort session = null;
            runtime.start();
            try {
                session = runtime.open(new MediaSessionSpec("dtmf", remoteOffer(remoteBase, 0), 10));
                int gatewayPort = Integer.parseInt(
                        session.localRtpAddress().substring(session.localRtpAddress().lastIndexOf(':') + 1));
                CountDownLatch detected = new CountDownLatch(1);
                AtomicReference<DtmfPacket> received = new AtomicReference<>();
                session.setDtmfListener(packet -> {
                    received.compareAndSet(null, packet);
                    detected.countDown();
                });

                // 非法 event 16 必须被丢弃，且不能终止后续合法 DTMF 的 OOB worker。
                byte[] invalidEvent = new byte[] {16, 10, 0, (byte) 160};
                byte[] invalidRtp = rtpPacket(101, 1, 0, invalidEvent);
                remoteRtp.send(new DatagramPacket(
                        invalidRtp,
                        invalidRtp.length,
                        InetAddress.getByName("127.0.0.1"),
                        gatewayPort));
                Thread.sleep(20);

                byte[] event = new byte[] {5, 10, 0, (byte) 160};
                for (int sequence = 2; sequence <= 4; sequence++) {
                    byte[] rtp = rtpPacket(101, sequence, 0, event);
                    remoteRtp.send(new DatagramPacket(
                            rtp,
                            rtp.length,
                            InetAddress.getByName("127.0.0.1"),
                            gatewayPort));
                    Thread.sleep(20);
                }

                assertThat(detected.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(received.get().digit()).isEqualTo("5");
                assertThat(received.get().durationMs()).isZero();
            } finally {
                if (session != null) {
                    session.close();
                }
                runtime.stop();
            }
        }
    }

    @Test
    void detectsTwoRapidIdenticalRfc2833EventsExactlyOnceEach() throws Exception {
        int localBase = findFreeUdpRange(48_000, 52_000, 4);
        int remoteBase = findFreeUdpRange(58_000, 62_000, 2);
        try (DatagramSocket remoteRtp = new DatagramSocket(remoteBase);
                DatagramSocket remoteRtcp = new DatagramSocket(remoteBase + 1)) {
            GatewayProperties properties = new GatewayProperties(
                    new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                    new GatewayProperties.Media(
                            "127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                    new GatewayProperties.Agent(8_000, 2_000));
            MediaCoreRuntime runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
            MediaSessionPort session = null;
            runtime.start();
            try {
                session = runtime.open(new MediaSessionSpec("dtmf-11", remoteOffer(remoteBase, 0), 10));
                int gatewayPort = Integer.parseInt(
                        session.localRtpAddress().substring(session.localRtpAddress().lastIndexOf(':') + 1));
                CountDownLatch detected = new CountDownLatch(2);
                List<DtmfPacket> received = new CopyOnWriteArrayList<>();
                session.setDtmfListener(packet -> {
                    received.add(packet);
                    detected.countDown();
                });

                int sequence = 100;
                sequence = sendTelephoneEvent(remoteRtp, gatewayPort, sequence, 10_000, 1, true);
                sendTelephoneEvent(remoteRtp, gatewayPort, sequence, 11_600, 1, true);

                assertThat(detected.await(2, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(200);
                assertThat(received).containsExactly(
                        new DtmfPacket("1", 0),
                        new DtmfPacket("1", 0));
            } finally {
                if (session != null) {
                    session.close();
                }
                runtime.stop();
            }
        }
    }

    @ParameterizedTest(name = "PT{0} 双向 RTP/PCM")
    @ValueSource(ints = {0, 8})
    void handlesBidirectionalPcmuAndPcmaRtp(int payloadType) throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 4);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 2);
        try (DatagramSocket remoteRtp = new DatagramSocket(remoteBase);
                DatagramSocket remoteRtcp = new DatagramSocket(remoteBase + 1)) {
            remoteRtp.setSoTimeout(4_000);

            GatewayProperties properties = new GatewayProperties(
                    new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                    new GatewayProperties.Media(
                            "127.0.0.1",
                            "127.0.0.1",
                            localBase,
                            localBase + 2,
                            20,
                            30),
                    new GatewayProperties.Agent(8_000, 2_000));
            MediaCoreRuntime runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
            MediaSessionPort session = null;
            runtime.start();
            try {
                session = runtime.open(new MediaSessionSpec(
                        "rtp-" + payloadType,
                        remoteOffer(remoteBase, payloadType),
                        20));
                int gatewayPort = Integer.parseInt(
                        session.localRtpAddress().substring(session.localRtpAddress().lastIndexOf(':') + 1));

                CountDownLatch inbound = new CountDownLatch(1);
                CountDownLatch afterWrap = new CountDownLatch(1);
                AtomicReference<PcmPacket> receivedPcm = new AtomicReference<>();
                session.setPcmListener(packet -> {
                    receivedPcm.compareAndSet(null, packet);
                    inbound.countDown();
                    if (packet.pcm16le()[1] >= 0x20) {
                        afterWrap.countDown();
                    }
                });

                byte[] linear = sineFrame();
                byte[] encoded = encode(payloadType, linear);
                byte[] marker = new byte[320];
                for (int offset = 1; offset < marker.length; offset += 2) {
                    marker[offset] = 0x30;
                }
                byte[] afterWrapEncoded = encode(payloadType, marker);
                long timestamp = (1L << 32) - 5 * 160;
                for (int sequence = 1; sequence <= 12; sequence++, timestamp += 160) {
                    byte[] wirePcm = timestamp < (1L << 32) ? encoded : afterWrapEncoded;
                    byte[] rtp = rtpPacket(payloadType, sequence, timestamp & 0xffff_ffffL, wirePcm);
                    remoteRtp.send(new DatagramPacket(
                            rtp,
                            rtp.length,
                            InetAddress.getByName("127.0.0.1"),
                            gatewayPort));
                    Thread.sleep(20);
                }

                assertThat(inbound.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(receivedPcm.get()).isNotNull();
                assertThat(receivedPcm.get().sampleRate()).isEqualTo(8_000);
                assertThat(receivedPcm.get().pcm16le()).hasSize(320).isNotEqualTo(new byte[320]);
                assertThat(afterWrap.await(3, TimeUnit.SECONDS)).isTrue();

                // Each downlink frame must be delivered by itself after the source has become idle.
                CountDownLatch transmitted = new CountDownLatch(3);
                for (int i = 0; i < 3; i++) {
                    Thread.sleep(60);
                    assertThat(session.offerModelPcm(1, linear, transmitted::countDown)).isTrue();
                    DatagramPacket outbound = receiveAudioRtp(remoteRtp, payloadType);
                    assertThat(outbound.getLength()).isEqualTo(12 + 160);
                    assertThat(Arrays.copyOfRange(outbound.getData(), 12, outbound.getLength())).isEqualTo(encoded);
                }
                assertThat(transmitted.await(1, TimeUnit.SECONDS)).isTrue();
            } finally {
                if (session != null) {
                    session.close();
                }
                runtime.stop();
            }
        }
    }

    @Test
    void outboundRtpAdvancesAcrossIdleCyclesAndMarksTheResumedTalkspurt() throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 4);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 2);
        var properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                new GatewayProperties.Agent(8_000, 2_000));
        var runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
        try (var receiver = new DatagramSocket(remoteBase);
                var rtcpReceiver = new DatagramSocket(remoteBase + 1)) {
            receiver.setSoTimeout(2000);
            runtime.start();
            try (var session = runtime.open(new MediaSessionSpec("rtp-idle", remoteOffer(remoteBase, 0), 20))) {
                byte[] pcm = sineFrame();
                assertThat(session.offerPcm(1, pcm)).isTrue();
                assertThat(session.offerPcm(1, pcm)).isTrue();
                DatagramPacket first = receiveAudioRtp(receiver, 0);
                DatagramPacket next = receiveAudioRtp(receiver, 0);

                Thread.sleep(300);
                assertThat(session.offerPcm(1, pcm)).isTrue();
                assertThat(session.offerPcm(1, pcm)).isTrue();
                DatagramPacket resumed = receiveAudioRtp(receiver, 0);
                DatagramPacket continued = receiveAudioRtp(receiver, 0);

                assertThat(rtpTimestampGap(first, next)).isEqualTo(160);
                assertThat(rtpTimestampGap(next, resumed)).isGreaterThanOrEqualTo(800);
                assertThat(rtpTimestampGap(resumed, continued)).isEqualTo(160);
                int sequenceGap = ByteBuffer.wrap(resumed.getData()).getShort(2)
                        - ByteBuffer.wrap(first.getData()).getShort(2);
                assertThat(sequenceGap & 0xffff).isEqualTo(2);
                assertThat(List.of(first, next, resumed, continued))
                        .extracting(packet -> (packet.getData()[1] & 0x80) != 0)
                        .containsExactly(true, false, true, false);
            } finally {
                runtime.stop();
            }
        }
    }

    private static long rtpTimestampGap(DatagramPacket earlier, DatagramPacket later) {
        int first = ByteBuffer.wrap(earlier.getData()).getInt(4);
        int second = ByteBuffer.wrap(later.getData()).getInt(4);
        return Integer.toUnsignedLong(second - first);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 8})
    void pacesEveryQueuedRtpFrameAfterAMixerStall(int payloadType) throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 4);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 2);
        var properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                new GatewayProperties.Agent(8_000, 2_000));
        var registry = new SimpleMeterRegistry();
        try (var receiver = new DatagramSocket(remoteBase);
                var rtcpReceiver = new DatagramSocket(remoteBase + 1)) {
            var runtime = new MediaCoreRuntime(properties, registry);
            receiver.setSoTimeout(2000);
            runtime.start();
            try (var session = runtime.open(new MediaSessionSpec("mixer-stall", remoteOffer(remoteBase, payloadType), 20))) {
                var scheduler = runtime.shards().get(0).scheduler();
                var frames = new ArrayList<byte[]>();
                var sentAt = new CopyOnWriteArrayList<Long>();
                int frameCount = 8;
                long[] queuedAt = new long[frameCount];
                var transmitted = new CountDownLatch(frameCount);
                try (var pause = new MediaPhaseHold(scheduler, PriorityQueueScheduler.MIXER_MIX_QUEUE)) {
                    pause.arm(() -> true);
                    pause.await();
                    for (int index = 0; index < frameCount; index++) {
                        byte[] pcm = new byte[MediaCorePcmSource.FRAME_BYTES];
                        Arrays.fill(pcm, (byte) (0x08 + index * 3));
                        frames.add(encode(payloadType, pcm));
                        queuedAt[index] = System.nanoTime();
                        assertThat(session.offerModelPcm(1, pcm, () -> {
                            sentAt.add(System.nanoTime());
                            transmitted.countDown();
                        })).isTrue();
                    }
                    Thread.sleep(140);
                }

                DatagramPacket previous = null;
                for (byte[] expected : frames) {
                    DatagramPacket packet = receiveAudioRtp(receiver, payloadType);
                    assertThat(Arrays.copyOfRange(packet.getData(), 12, packet.getLength())).isEqualTo(expected);
                    if (previous != null) {
                        int sequenceGap = ByteBuffer.wrap(packet.getData()).getShort(2)
                                - ByteBuffer.wrap(previous.getData()).getShort(2);
                        assertThat(sequenceGap & 0xffff).isEqualTo(1);
                        assertThat(rtpTimestampGap(previous, packet)).isEqualTo(160);
                    }
                    previous = packet;
                }
                assertThat(transmitted.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(sentAt).hasSize(frameCount);
                assertPacedAudio(queuedAt, sentAt, registry, "mixer stall, payload " + payloadType);
            } finally {
                runtime.stop();
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void keepsUpWithFiftyAudioFramesPerSecondWithoutDropsOrExcessiveQueueing() throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 4);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 2);
        var properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                new GatewayProperties.Agent(8_000, 2_000));
        var registry = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(properties, registry);
        int frameCount = 240;
        long[] queuedAt = new long[frameCount];
        var sentAt = new CopyOnWriteArrayList<Long>();
        var transmitted = new CountDownLatch(frameCount);
        try (var receiver = new DatagramSocket(remoteBase);
                var rtcpReceiver = new DatagramSocket(remoteBase + 1)) {
            receiver.setSoTimeout(2000);
            receiver.setReceiveBufferSize(128 * 1024);
            runtime.start();
            try (var sourceClock = Selector.open();
                    var session = runtime.open(new MediaSessionSpec("rtp-continuous", remoteOffer(remoteBase, 0), 20))) {
                var captured = new CompletableFuture<List<DatagramPacket>>();
                var reader = new Thread(() -> {
                    try {
                        var packets = new ArrayList<DatagramPacket>(frameCount);
                        for (int index = 0; index < frameCount; index++) {
                            packets.add(receiveAudioRtp(receiver, 0));
                        }
                        captured.complete(packets);
                    } catch (Exception | AssertionError error) {
                        captured.completeExceptionally(error);
                    }
                }, "test-rtp-receiver");
                reader.setDaemon(true);
                reader.start();
                long start = System.nanoTime();
                for (int index = 0; index < frameCount; index++) {
                    long deadline = start + TimeUnit.MILLISECONDS.toNanos(20L * index);
                    long remaining;
                    while ((remaining = deadline - System.nanoTime()) > 0) {
                        sourceClock.select(1 + TimeUnit.NANOSECONDS.toMillis(remaining - 1));
                    }
                    byte[] pcm = indexedAudioFrame(index);
                    queuedAt[index] = System.nanoTime();
                    assertThat(session.offerModelPcm(1, pcm, () -> {
                        sentAt.add(System.nanoTime());
                        transmitted.countDown();
                    })).isTrue();
                }

                DatagramPacket previous = null;
                List<DatagramPacket> packets = captured.get(3, TimeUnit.SECONDS);
                for (int index = 0; index < frameCount; index++) {
                    DatagramPacket packet = packets.get(index);
                    assertThat(Arrays.copyOfRange(packet.getData(), 12, packet.getLength()))
                            .as("payload for packet %s", index + 1)
                            .isEqualTo(encode(0, indexedAudioFrame(index)));
                    if (previous != null) {
                        int sequenceGap = ByteBuffer.wrap(packet.getData()).getShort(2)
                                - ByteBuffer.wrap(previous.getData()).getShort(2);
                        assertThat(sequenceGap & 0xffff).isEqualTo(1);
                    }
                    previous = packet;
                }
                assertThat(transmitted.await(1, TimeUnit.SECONDS)).isTrue();
                double rate = assertPacedAudio(queuedAt, sentAt, registry, "continuous PCMU");
                assertThat(rate).isBetween(49.0, 51.0);
            } finally {
                runtime.stop();
            }
        } finally {
            registry.close();
        }
    }

    private static byte[] indexedAudioFrame(int index) {
        byte[] pcm = sineFrame();
        ByteBuffer samples = ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int bit = 0; bit < 8; bit++) {
            samples.putShort(bit * Short.BYTES, (short) ((index & (1 << bit)) == 0 ? -6000 : 6000));
        }
        return pcm;
    }

    private static double assertPacedAudio(long[] queuedAt, List<Long> sentAt,
            SimpleMeterRegistry registry, String scenario) {
        long[] delays = new long[queuedAt.length];
        long minGap = Long.MAX_VALUE;
        for (int index = 0; index < queuedAt.length; index++) {
            delays[index] = sentAt.get(index) - queuedAt[index];
            if (index > 0) {
                minGap = Math.min(minGap, sentAt.get(index) - sentAt.get(index - 1));
            }
        }
        double inputRate = (queuedAt.length - 1) * 1e9 / (queuedAt[queuedAt.length - 1] - queuedAt[0]);
        System.out.printf("RTP %s: inputRate=%.2f/s first/last enqueue-to-UDP=%.1f/%.1fms%n",
                scenario, inputRate, delays[0] / 1e6, delays[delays.length - 1] / 1e6);
        Arrays.sort(delays);
        double drops = registry.get("speech.gateway.outbound.queue.drops").counter().count();
        double rate = (sentAt.size() - 1) * 1e9 / (sentAt.get(sentAt.size() - 1) - sentAt.get(0));
        System.out.printf("RTP %s: frames=%d rate=%.2f/s minGap=%.3fms PCM-to-UDP p50/p95/max=%.3f/%.3f/%.3fms drops=%.0f%n",
                scenario, sentAt.size(), rate, minGap / 1e6, delays[(delays.length - 1) / 2] / 1e6,
                delays[(int) Math.ceil(delays.length * .95) - 1] / 1e6, delays[delays.length - 1] / 1e6, drops);
        // The measured receipt follows UDP submission. Allow for jitter in its own callback.
        assertThat(minGap).isGreaterThanOrEqualTo(TimeUnit.MICROSECONDS.toNanos(9_000));
        assertThat(delays[delays.length - 1]).isLessThan(TimeUnit.MILLISECONDS.toNanos(500));
        assertThat(drops).isZero();
        return rate;
    }

    @Test
    void discardsAnInterruptedFrameWaitingForRtpWithoutStallingAnotherCallOnTheSameShard() throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 6);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 4);
        var media = new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 4, 20, 30);
        var registry = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(new GatewayProperties(null, media, null), registry);
        try (var firstPhone = new DatagramSocket(remoteBase);
                var secondPhone = new DatagramSocket(remoteBase + 2)) {
            firstPhone.setSoTimeout(1000);
            secondPhone.setSoTimeout(1000);
            runtime.start();
            try (var first = runtime.open(new MediaSessionSpec("waiting-call", remoteOffer(remoteBase, 0), 20));
                    var second = runtime.open(new MediaSessionSpec("other-call", remoteOffer(remoteBase + 2, 0), 20))) {
                Object audioChannel = ReflectionTestUtils.getField(first, "channel");
                Object rtpChannel = ReflectionTestUtils.getField(audioChannel, "rtpChannel");
                Object transmitter = ReflectionTestUtils.getField(rtpChannel, "transmitter");
                Object originalScheduler = ReflectionTestUtils.getField(transmitter, "pacingScheduler");
                var pausedScheduler = mock(ScheduledExecutorService.class);
                var wakeup = mock(ScheduledFuture.class);
                var delayed = new CompletableFuture<Runnable>();
                when(pausedScheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS)))
                        .thenAnswer(invocation -> {
                            delayed.complete(invocation.getArgument(0));
                            return wakeup;
                        });
                ReflectionTestUtils.setField(transmitter, "pacingScheduler", pausedScheduler);

                byte[] oldAudio = indexedAudioFrame(42);
                byte[] newAudio = indexedAudioFrame(43);
                var oldReceipts = new AtomicInteger();
                assertThat(first.offerModelPcm(1, oldAudio, oldReceipts::incrementAndGet)).isTrue();
                Runnable staleWakeup = delayed.get(1, TimeUnit.SECONDS);
                assertThat(first.hasQueuedModelAudio(1)).isTrue();
                assertThat(second.offerModelPcm(1, newAudio, null)).isTrue();
                DatagramPacket other = receiveAudioRtp(secondPhone, 0);
                assertThat(Arrays.copyOfRange(other.getData(), 12, other.getLength())).isEqualTo(encode(0, newAudio));

                first.advanceGeneration(2);
                verify(wakeup).cancel(false);
                assertThat(first.hasQueuedModelAudio(1)).isFalse();
                ReflectionTestUtils.setField(transmitter, "pacingScheduler", originalScheduler);
                staleWakeup.run();
                assertThat(first.offerModelPcm(2, newAudio, null)).isTrue();
                DatagramPacket resumed = receiveAudioRtp(firstPhone, 0);
                assertThat(Arrays.copyOfRange(resumed.getData(), 12, resumed.getLength())).isEqualTo(encode(0, newAudio));
                assertThat(oldReceipts).hasValue(0);
            } finally {
                runtime.stop();
            }
        } finally {
            registry.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "8,false", "8,true"})
    void discardsMixedAudioFromBeforeAnInterrupt(int payloadType, boolean modelAudio) throws Exception {
        int localBase = findFreeUdpRange(43_000, 48_000, 4);
        int remoteBase = findFreeUdpRange(53_000, 58_000, 2);
        var properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", localBase, localBase + 2, 20, 30),
                new GatewayProperties.Agent(8_000, 2_000));
        var registry = new SimpleMeterRegistry();
        try (var receiver = new DatagramSocket(remoteBase);
                var rtcpReceiver = new DatagramSocket(remoteBase + 1)) {
            var runtime = new MediaCoreRuntime(properties, registry);
            receiver.setSoTimeout(2000);
            runtime.start();
            try (var session = runtime.open(new MediaSessionSpec("cutover", remoteOffer(remoteBase, payloadType), 20))) {
                byte[] oldPcm = sineFrame();
                byte[] newPcm = new byte[MediaCorePcmSource.FRAME_BYTES];
                Arrays.fill(newPcm, (byte) 0x16);
                assertThat(session.offerPcm(1, oldPcm)).isTrue();
                DatagramPacket before = receiveAudioRtp(receiver, payloadType);

                var scheduler = runtime.shards().get(0).scheduler();
                Object channel = ReflectionTestUtils.getField(session, "channel");
                Object rtpChannel = ReflectionTestUtils.getField(channel, "rtpChannel");
                var transmitter = (RtpTransmitter) ReflectionTestUtils.getField(rtpChannel, "transmitter");
                var mixed = (ConcurrentCyclicFIFO<?>) ReflectionTestUtils.getField(
                        transmitter.getRtpOutput().getAudioOutput(), "buffer");
                var oldTransmitted = new AtomicInteger();
                var newTransmitted = new CountDownLatch(1);
                try (var afterMix = new MediaPhaseHold(scheduler, PriorityQueueScheduler.MIXER_MIX_QUEUE);
                        var beforeInput = new MediaPhaseHold(scheduler, PriorityQueueScheduler.UDP_MANAGER_QUEUE)) {
                    beforeInput.arm(() -> true);
                    beforeInput.await();
                    assertThat(modelAudio ? session.offerModelPcm(1, oldPcm, oldTransmitted::incrementAndGet)
                            : session.offerPcm(1, oldPcm)).isTrue();
                    afterMix.arm(() -> mixed.size() > 0);
                    beforeInput.close();
                    afterMix.await();
                    session.advanceGeneration(2);
                    assertThat(session.offerPcm(1, oldPcm)).isFalse();
                    assertThat(session.offerModelPcm(2, newPcm, newTransmitted::countDown)).isTrue();
                    Thread.sleep(140);
                }

                DatagramPacket after = receiveAudioRtp(receiver, payloadType);
                assertThat(Arrays.copyOfRange(after.getData(), 12, after.getLength()))
                        .isEqualTo(encode(payloadType, newPcm));
                int sequenceGap = ByteBuffer.wrap(after.getData()).getShort(2)
                        - ByteBuffer.wrap(before.getData()).getShort(2);
                assertThat(sequenceGap & 0xffff).isEqualTo(1);
                assertThat(newTransmitted.await(1, TimeUnit.SECONDS)).isTrue();
                receiver.setSoTimeout(100);
                assertThatThrownBy(() -> receiver.receive(new DatagramPacket(new byte[2048], 2048)))
                        .isInstanceOf(SocketTimeoutException.class);
                assertThat(oldTransmitted).hasValue(0);
            } finally {
                runtime.stop();
            }
            assertThat(runtime.shards()).isEmpty();
        } finally {
            registry.close();
        }
    }

    private static final class MediaPhaseHold implements AutoCloseable {
        private final PriorityQueueScheduler scheduler;
        private final int queue;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        private MediaPhaseHold(PriorityQueueScheduler scheduler, int queue) {
            this.scheduler = scheduler;
            this.queue = queue;
        }

        private void arm(BooleanSupplier ready) {
            scheduler.submit(new Task() {
                @Override
                public int getQueueNumber() {
                    return queue;
                }

                @Override
                public long perform() {
                    // Let other mixer workers finish preparing the packet before holding the phase.
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                    while (!ready.getAsBoolean() && System.nanoTime() < deadline && released.getCount() != 0) {
                        LockSupport.parkNanos(50_000);
                    }
                    if (ready.getAsBoolean()) {
                        entered.countDown();
                        try {
                            released.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    } else if (released.getCount() != 0) {
                        scheduler.submit(this, queue);
                    }
                    return 0;
                }
            }, queue);
        }

        private void await() throws InterruptedException {
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
        }

        @Override
        public void close() {
            released.countDown();
        }
    }

    @Test
    void rtpTransmitterComparesTimestampsInRtpClockUnits() throws Exception {
        InetAddress localhost = InetAddress.getByName("127.0.0.1");
        try (var receiver = new DatagramSocket(new InetSocketAddress(localhost, 0));
                var channel = DatagramChannel.open()) {
            receiver.setSoTimeout(2000);
            channel.connect(receiver.getLocalSocketAddress());
            var wallClock = new WallClock();
            var clock = new RtpClock(wallClock);
            var scheduler = new PriorityQueueScheduler();
            scheduler.setClock(wallClock);
            var transmitter = new RtpTransmitter(scheduler, clock, new RtpStatistics(clock, 1234));
            var format = AVProfile.audio.find(0);
            var formats = new RTPFormats(1);
            formats.add(format);
            transmitter.setFormatMap(formats);
            transmitter.setChannel(channel);
            var transmitted = new AtomicInteger();

            for (long millis : new long[] {20, 20, 160, 180}) {
                Frame frame = Memory.allocate(160);
                frame.setOffset(0);
                frame.setLength(160);
                frame.setFormat(format.getFormat());
                frame.setTimestamp(TimeUnit.MILLISECONDS.toNanos(millis));
                frame.setTransmitCallback(transmitted::incrementAndGet);
                transmitter.send(frame);
            }

            List<Long> timestamps = new ArrayList<>();
            long timestamp;
            do {
                DatagramPacket packet = receiveAudioRtp(receiver, 0);
                timestamp = Integer.toUnsignedLong(ByteBuffer.wrap(packet.getData()).getInt(4));
                timestamps.add(timestamp);
            } while (timestamp != 1440);
            assertThat(timestamps).containsExactly(160L, 1280L, 1440L);
            assertThat(transmitted).hasValue(3);
        }
    }

    private static DatagramPacket receiveAudioRtp(DatagramSocket socket, int payloadType) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            byte[] buffer = new byte[2_048];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException timeout) {
                break;
            }
            if (packet.getLength() >= 12 && (buffer[1] & 0x7f) == payloadType) {
                return packet;
            }
        }
        throw new AssertionError("未收到 PT" + payloadType + " 的下行 RTP 包");
    }

    private static int localRtpPort(MediaSessionPort session) {
        String address = session.localRtpAddress();
        return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
    }

    private static byte[] encode(int payloadType, byte[] linear) {
        Codec encoder = payloadType == 0
                ? new org.restcomm.media.core.codec.g711.ulaw.Encoder()
                : new org.restcomm.media.core.codec.g711.alaw.Encoder();
        Frame input = Memory.allocate(linear.length);
        Frame output = null;
        try {
            System.arraycopy(linear, 0, input.getData(), 0, linear.length);
            input.setOffset(0);
            input.setLength(linear.length);
            input.setDuration(20_000_000L);
            output = encoder.process(input);
            return Arrays.copyOf(output.getData(), output.getLength());
        } finally {
            if (output != null) {
                output.recycle();
            }
            input.recycle();
        }
    }

    private static byte[] sineFrame() {
        byte[] linear = new byte[320];
        for (int sample = 0; sample < 160; sample++) {
            short value = (short) (Math.sin(sample * Math.PI / 20.0) * 10_000);
            linear[sample * 2] = (byte) value;
            linear[sample * 2 + 1] = (byte) (value >>> 8);
        }
        return linear;
    }

    private static byte[] rtpPacket(int payloadType, int sequence, long timestamp, byte[] payload) {
        return rtpPacket(payloadType, sequence, timestamp, payload, sequence == 1);
    }

    private static byte[] rtpPacket(
            int payloadType, int sequence, long timestamp, byte[] payload, boolean marker) {
        byte[] packet = new byte[12 + payload.length];
        packet[0] = (byte) 0x80;
        packet[1] = (byte) (payloadType | (marker ? 0x80 : 0));
        packet[2] = (byte) (sequence >>> 8);
        packet[3] = (byte) sequence;
        packet[4] = (byte) (timestamp >>> 24);
        packet[5] = (byte) (timestamp >>> 16);
        packet[6] = (byte) (timestamp >>> 8);
        packet[7] = (byte) timestamp;
        packet[8] = 0x12;
        packet[9] = 0x34;
        packet[10] = 0x56;
        packet[11] = 0x78;
        System.arraycopy(payload, 0, packet, 12, payload.length);
        return packet;
    }

    private static int sendTelephoneEvent(
            DatagramSocket socket,
            int gatewayPort,
            int firstSequence,
            long timestamp,
            int tone,
            boolean includeEnd) throws Exception {
        int sequence = firstSequence;
        for (int duration : new int[] {160, 320}) {
            byte[] payload = new byte[] {
                (byte) tone, 10, (byte) (duration >>> 8), (byte) duration
            };
            byte[] rtp = rtpPacket(101, sequence++, timestamp, payload, duration == 160);
            socket.send(new DatagramPacket(
                    rtp, rtp.length, InetAddress.getByName("127.0.0.1"), gatewayPort));
        }
        if (includeEnd) {
            for (int repeat = 0; repeat < 3; repeat++) {
                int duration = 480;
                byte[] payload = new byte[] {
                    (byte) tone, (byte) 0x8a, (byte) (duration >>> 8), (byte) duration
                };
                byte[] rtp = rtpPacket(101, sequence++, timestamp, payload, false);
                socket.send(new DatagramPacket(
                        rtp, rtp.length, InetAddress.getByName("127.0.0.1"), gatewayPort));
            }
        }
        return sequence;
    }

    private static String remoteOffer(int port, int payloadType) {
        String codec = payloadType == 0 ? "PCMU" : "PCMA";
        return "v=0\r\n"
                + "o=- 1 1 IN IP4 127.0.0.1\r\n"
                + "s=rtp-test\r\n"
                + "c=IN IP4 127.0.0.1\r\n"
                + "t=0 0\r\n"
                + "m=audio " + port + " RTP/AVP " + payloadType + " 101\r\n"
                + "a=rtpmap:" + payloadType + " " + codec + "/8000\r\n"
                + "a=rtpmap:101 telephone-event/8000\r\n"
                + "a=fmtp:101 0-15\r\n"
                + "a=ptime:20\r\n"
                + "a=sendrecv\r\n";
    }

    private static int findFreeUdpRange(int start, int end, int count) throws Exception {
        for (int port = start; port < end; port += 4) {
            DatagramSocket[] sockets = new DatagramSocket[count];
            try {
                for (int offset = 0; offset < count; offset++) {
                    sockets[offset] = new DatagramSocket(port + offset);
                }
                return port;
            } catch (SocketException error) {
                if ("Operation not permitted".equals(error.getMessage())) {
                    Assumptions.abort("当前沙箱禁止 UDP bind；在本机或授权网络测试中执行双向 RTP 测试");
                }
            } finally {
                for (DatagramSocket socket : sockets) {
                    if (socket != null) {
                        socket.close();
                    }
                }
            }
        }
        throw new IllegalStateException("没有可用的 UDP 测试端口范围");
    }
}
