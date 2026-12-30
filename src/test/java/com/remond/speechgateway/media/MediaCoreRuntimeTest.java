package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.RecordingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.Task;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restcomm.media.core.scheduler.ServiceScheduler;
import org.springframework.test.util.ReflectionTestUtils;

class MediaCoreRuntimeTest {
    private static final String PROBE = "probe-1234567890abcdef1234567890abcdef";

    @Test
    void startsAllocatesRealAudioChannelAndReleasesIt() throws Exception {
        int localRtpPort = findFreeEvenUdpPair();
        GatewayProperties properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media(
                        "127.0.0.1",
                        "127.0.0.1",
                        localRtpPort,
                        localRtpPort + 2,
                        50,
                        30),
                new GatewayProperties.Agent(16_000, 2_000));
        MediaCoreRuntime runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());

        runtime.start();
        assertThat(runtime.isRunning()).isTrue();

        MediaSessionPort session = runtime.open(new MediaSessionSpec(
                "runtime-test",
                remoteOffer("127.0.0.1", 31_000, 0),
                10));
        try {
            assertThat(session.localRtpAddress()).isEqualTo("127.0.0.1:" + (localRtpPort + 2));
            assertThat(session.sdpAnswer())
                    .contains("m=audio " + (localRtpPort + 2) + " RTP/AVP")
                    .contains("pcmu/8000")
                    .contains("telephone-event/8000")
                    .contains("cname:speech-gateway.local")
                    .doesNotContainPattern("(?<!\\r)\\n")
                    .contains("\r\n");
        } finally {
            session.close();
            runtime.stop();
        }

        assertThat(runtime.isRunning()).isFalse();
        try (DatagramSocket rtp = new DatagramSocket(localRtpPort + 2);
                DatagramSocket rtcp = new DatagramSocket(localRtpPort + 3)) {
            assertThat(rtp.isBound()).isTrue();
            assertThat(rtcp.isBound()).isTrue();
        }
    }

    @Test
    void suspendedRecordingPreparationDoesNotBlockPlainOpen(@TempDir Path directory) throws Exception {
        var prepareStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        int port = findFreeEvenUdpPair();
        var properties = new GatewayProperties(null,
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", port, port + 2, 50, 30), null);
        var runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry(),
                new RecordingProperties(directory, Set.of(PROBE))) {
            @Override
            CallRecording.Prepared prepareRecording(String id) {
                if (PROBE.equals(id)) {
                    prepareStarted.countDown();
                    waitForRelease(release);
                }
                return super.prepareRecording(id);
            }
        };
        runtime.start();
        var recorded = CompletableFuture.supplyAsync(() -> runtime.open(
                new MediaSessionSpec(PROBE, remoteOffer("127.0.0.1", 31_000, 0), 10)));
        try {
            assertThat(prepareStarted.await(2, TimeUnit.SECONDS)).isTrue();
            var regular = CompletableFuture.supplyAsync(() -> runtime.open(
                    new MediaSessionSpec("regular", remoteOffer("127.0.0.1", 31_002, 0), 10)));
            regular.get(2, TimeUnit.SECONDS).close();
            assertThat(recorded).isNotDone();
            assertThat(directory.resolve("regular")).doesNotExist();
        } finally {
            release.countDown();
            try {
                recorded.get(2, TimeUnit.SECONDS).close();
            } finally {
                runtime.stop();
            }
        }
        assertThat(directory.resolve(PROBE).resolve("status.json")).exists();
    }

    @Test
    void stopFinalizesClosedAndActiveRecordings(@TempDir Path directory) throws Exception {
        int port = findFreeEvenUdpPair();
        String activeId = "probe-22222222222222222222222222222222";
        var properties = new GatewayProperties(null,
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", port, port + 2, 50, 30), null);
        var runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry(),
                new RecordingProperties(directory, Set.of(PROBE, activeId)));
        runtime.start();
        try {
            var closed = runtime.open(new MediaSessionSpec(PROBE, remoteOffer("127.0.0.1", 31_000, 0), 10));
            runtime.open(new MediaSessionSpec(activeId, remoteOffer("127.0.0.1", 31_002, 8), 10));
            closed.close();
        } finally {
            runtime.stop();
        }
        for (String id : Set.of(PROBE, activeId)) {
            Path capture = directory.resolve(id);
            assertThat(Files.readString(capture.resolve("status.json"))).contains("\"complete\":true");
            assertThat(Files.size(capture.resolve("call.wav"))).isGreaterThanOrEqualTo(44);
            assertThat(capture.resolve("call.wav.part")).doesNotExist();
        }
        runtime.start();
        runtime.stop();
    }

    @Test
    void stalledShardStopsAcceptingNewCallsAndCanRecover() throws Exception {
        var runtime = new MediaCoreRuntime(new GatewayProperties(null, null, null), new SimpleMeterRegistry());
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        runtime.start();
        try {
            var shard = runtime.shards().get(0);
            shard.scheduler().submit(new Task() {
                @Override public int getQueueNumber() { return PriorityQueueScheduler.MIXER_MIX_QUEUE; }
                @Override public long perform() {
                    entered.countDown();
                    waitForRelease(resume);
                    return 0;
                }
            }, PriorityQueueScheduler.MIXER_MIX_QUEUE);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(4)).until(() -> runtime.readyShardCount() == 0);
            assertThat(shard.scheduler().isHealthy()).isTrue();
            assertThatThrownBy(() -> runtime.open(new MediaSessionSpec(
                    "stalled-shard", remoteOffer("127.0.0.1", 31_000, 0), 10)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("无健康");
            resume.countDown();
            await().atMost(Duration.ofSeconds(2)).until(() -> runtime.readyShardCount() == 1);
        } finally {
            resume.countDown();
            runtime.stop();
        }
    }

    @Test
    void stalledUdpPollsRejectNewCallsAndRecoverAfterWorkersResume() throws Exception {
        int port = findFreeEvenUdpPair();
        var properties = new GatewayProperties(null,
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", port, port + 2, 50, 30), null);
        var registry = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(properties, registry);
        var entered = new CountDownLatch(ServiceScheduler.POOL_SIZE);
        var resume = new CountDownLatch(1);
        var specification = new MediaSessionSpec("udp-stall", remoteOffer("127.0.0.1", 31_000, 0), 10);
        runtime.start();
        try {
            var service = (ServiceScheduler) ReflectionTestUtils.getField(runtime, "serviceScheduler");
            for (int worker = 0; worker < ServiceScheduler.POOL_SIZE; worker++) {
                service.submit(() -> {
                    entered.countDown();
                    waitForRelease(resume);
                });
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(4)).until(() -> !runtime.isUdpReady());
            assertThat(runtime.readyShardCount()).isEqualTo(1);
            assertThat(registry.get("speech.gateway.media.udp.ready").gauge().value()).isZero();
            assertThatThrownBy(() -> runtime.open(specification))
                    .isInstanceOf(MediaTransportUnavailableException.class);

            resume.countDown();
            await().atMost(Duration.ofSeconds(2)).until(runtime::isUdpReady);
            assertThat(registry.get("speech.gateway.media.udp.ready").gauge().value()).isEqualTo(1.0);
            try (var session = runtime.open(specification)) {
                assertThat(session.localRtpAddress()).startsWith("127.0.0.1:");
            }
        } finally {
            resume.countDown();
            runtime.stop();
        }
    }

    @Test
    void releasesActualUdpPairWhileOldCallbackIsStillRunning() throws Exception {
        int port = findFreeEvenUdpPair();
        var properties = new GatewayProperties(null,
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", port, port + 2, 50, 30), null);
        var runtime = new MediaCoreRuntime(properties, new SimpleMeterRegistry());
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        runtime.start();
        try (var session = runtime.open(new MediaSessionSpec(
                "close-with-callback", remoteOffer("127.0.0.1", 31_000, 0), 10))) {
            session.dispatchSipAnswer(() -> {
                entered.countDown();
                waitForRelease(resume);
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            session.close();
            assertThat(session.callbacksStopped().toCompletableFuture()).isNotDone();
            // The UDP selector can deregister cancelled channels after close() returns.
            await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(1)).until(() -> {
                try (var rtp = new DatagramSocket(port + 2); var rtcp = new DatagramSocket(port + 3)) {
                    return rtp.isBound() && rtcp.isBound();
                } catch (java.net.BindException selectorDeregistering) {
                    return false;
                }
            });
            assertThat(session.callbacksStopped().toCompletableFuture()).isNotDone();
            resume.countDown();
            session.callbacksStopped().toCompletableFuture().get(2, TimeUnit.SECONDS);
        } finally {
            resume.countDown();
            runtime.stop();
        }
    }

    private static void waitForRelease(CountDownLatch latch) {
        while (latch.getCount() != 0) {
            try {
                latch.await();
            } catch (InterruptedException expected) {
                // Simulate work that cannot be interrupted by a close request.
            }
        }
    }

    private static String remoteOffer(String host, int port, int codecPayloadType) {
        String codec = codecPayloadType == 0 ? "PCMU" : "PCMA";
        return "v=0\r\n"
                + "o=- 1 1 IN IP4 " + host + "\r\n"
                + "s=runtime-test\r\n"
                + "c=IN IP4 " + host + "\r\n"
                + "t=0 0\r\n"
                + "m=audio " + port + " RTP/AVP " + codecPayloadType + " 101\r\n"
                + "a=rtpmap:" + codecPayloadType + " " + codec + "/8000\r\n"
                + "a=rtpmap:101 telephone-event/8000\r\n"
                + "a=fmtp:101 0-15\r\n"
                + "a=ptime:20\r\n"
                + "a=sendrecv\r\n";
    }

    private static int findFreeEvenUdpPair() throws Exception {
        for (int port = 42_000; port < 52_000; port += 4) {
            try (DatagramSocket first = new DatagramSocket(port);
                    DatagramSocket second = new DatagramSocket(port + 1);
                    DatagramSocket third = new DatagramSocket(port + 2);
                    DatagramSocket fourth = new DatagramSocket(port + 3)) {
                return port;
            } catch (SocketException error) {
                if ("Operation not permitted".equals(error.getMessage())) {
                    Assumptions.abort("当前沙箱禁止 UDP bind；在本机或授权网络测试中执行真实 RTP 生命周期测试");
                }
                // 端口被占用时继续寻找完整的 RTP/RTCP 测试端口范围。
            }
        }
        throw new IllegalStateException("没有可用的本地 UDP 测试端口");
    }
}
