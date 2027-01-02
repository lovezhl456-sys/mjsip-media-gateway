package com.remond.speechgateway.sip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.SessionSetupProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.DtmfPacket;
import com.remond.speechgateway.media.MediaRuntimePort;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.MediaSessionSpec;
import com.remond.speechgateway.media.MediaTransportUnavailableException;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SessionSetupException;
import com.remond.speechgateway.service.SpeechPipeline;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.zoolu.net.UdpSocket;

class SipUdpServerTest {

    private static final String SDP_OFFER = "v=0\r\n"
            + "o=FreeSWITCH 1 2 IN IP4 127.0.0.1\r\n"
            + "s=FreeSWITCH\r\n"
            + "c=IN IP4 127.0.0.1\r\n"
            + "t=0 0\r\n"
            + "m=audio 19000 RTP/AVP 8 0 101\r\n"
            + "a=rtpmap:8 PCMA/8000\r\n"
            + "a=rtpmap:0 PCMU/8000\r\n"
            + "a=rtpmap:101 telephone-event/8000\r\n"
            + "a=ptime:20\r\n"
            + "a=sendrecv\r\n";
    private static final String SDP_ANSWER = "v=0\r\n"
            + "o=speech-gateway 1 1 IN IP4 127.0.0.1\r\n"
            + "s=Speech Gateway\r\n"
            + "c=IN IP4 127.0.0.1\r\n"
            + "t=0 0\r\n"
            + "m=audio 40000 RTP/AVP 0 101\r\n"
            + "a=rtpmap:0 PCMU/8000\r\n"
            + "a=rtpmap:101 telephone-event/8000\r\n"
            + "a=ptime:20\r\n"
            + "a=sendrecv\r\n";

    private SessionManager sessionManager;
    private TrackingMediaRuntime mediaRuntime;
    private SipUdpServer server;

    @BeforeEach
    void startServer() {
        GatewayProperties properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                null,
                new GatewayProperties.Agent(16_000, 2_000));
        mediaRuntime = new TrackingMediaRuntime();
        sessionManager = new SessionManager(
                mediaRuntime,
                new SpeechPipeline(List.of(), List.of(), List.of()),
                properties,
                new SimpleMeterRegistry());
        server = new SipUdpServer(sessionManager, properties);
        try {
            server.start();
        } catch (IllegalStateException error) {
            if (causedByDeniedUdpBind(error)) {
                Assumptions.abort("当前沙箱禁止 UDP bind；在本机或授权网络测试中执行 SIP 回环测试");
            }
            throw error;
        }
    }

    @AfterEach
    void stopServer() throws Exception {
        if (server != null) {
            server.stop();
        }
        sessionManager.closeAll();
    }

    @Test
    void rejectsAnRtpPortWithoutRoomForItsRtcpPortBeforeAllocatingMedia() throws Exception {
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "invalid-rtcp-pair", "1", "initial", "",
                    SDP_OFFER.replace("m=audio 19000 ", "m=audio 65535 "));

            assertThat(receive(client, 488)).contains("CSeq: 1 INVITE");
            assertThat(mediaRuntime.openCount.get()).isZero();
        }
    }

    @Test
    void ackDoesNotWaitForAnInProgressMediaCallback() throws Exception {
        server.stop();
        sessionManager.closeAll();
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                null, new GatewayProperties.Agent(16000, 2000));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override public void onAudio(String id, long generation, PcmPacket audio) {
                holdOpen(entered, release).run();
            }
        };
        sessionManager = new SessionManager(mediaRuntime, pipeline, properties, new SimpleMeterRegistry());
        server = new SipUdpServer(sessionManager, properties);
        server.start();
        try (DatagramSocket call = client(); DatagramSocket unrelated = client()) {
            send(call, "INVITE", "ack-media-lock", "1", "invite", "", SDP_OFFER);
            String tag = toTag(receive(call, 200));
            var callback = CompletableFuture.runAsync(
                    () -> mediaRuntime.lastOpened.pcmListener.accept(new PcmPacket(new byte[320], 8000, 0)));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                send(call, "ACK", "ack-media-lock", "1", "ack", tag, "");
                unrelated.setSoTimeout(250);
                send(unrelated, "OPTIONS", "unrelated-options-ack", "1", "options", "", "");
                receive(unrelated, 200);
                assertThat(callback).isNotDone();
            } finally {
                release.countDown();
            }
            callback.get(2, TimeUnit.SECONDS);
            send(call, "BYE", "ack-media-lock", "2", "bye", tag, "");
            receive(call, 200);
        } finally {
            release.countDown();
        }
    }

    @Test
    void rejectsInviteButKeepsSipResponsiveWhenUdpMediaIsUnavailable() throws Exception {
        mediaRuntime.beforeOpen = () -> {
            throw new MediaTransportUnavailableException();
        };
        int slots = sessionManager.availableMediaSlots();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "udp-not-ready", "1", "initial", "", SDP_OFFER);
            send(client, "ACK", "udp-not-ready", "1", "initial", toTag(receive(client, 503)), "");
            send(client, "OPTIONS", "sip-alive", "1", "options", "", "");
            receive(client, 200);
        }
        assertThat(sessionManager.availableMediaSlots()).isEqualTo(slots);
    }

    @Test
    void answersOptionsAndRejectsAnUnknownDialog() throws Exception {
        try (DatagramSocket client = client()) {
            send(client, "OPTIONS", "options-1", "1", "options", "", "");
            assertThat(receive(client, 200)).contains("Allow:");
            send(client, "BYE", "unknown", "2", "bye", ";tag=wrong", "");
            receive(client, 481);
        }
        assertThat(mediaRuntime.openCount.get()).isZero();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> points(CallJournal journal) {
        return (List<Map<String,Object>>)journal.snapshot().get("events");
    }

    private void startDiagnosticRoute(SpeechPipeline pipeline,SipUdpServer.JournalSource journals) {
        server.stop();
        sessionManager.closeAll();
        var properties=new GatewayProperties(new GatewayProperties.Sip("127.0.0.1",0,"127.0.0.1"),
                null,new GatewayProperties.Agent(16_000,2_000));
        var route=new SipRoutingProperties.Route(SpeechSettings.Mode.ATD_CASCADE,null,16_000,false,10);
        var routing=new SipRoutingProperties(Map.of("9989",route),Map.of());
        sessionManager=new SessionManager(mediaRuntime,pipeline,properties,new SimpleMeterRegistry());
        server=new SipUdpServer(sessionManager,properties,routing,32,journals);
        server.start();
    }

    @Test void acceptedSipCallCarriesOneJournalAndReportsMediaBeforeBackendClose() throws Exception {
        var journal=CallJournal.inMemory();
        var opened=new AtomicReference<SpeechBackend.TracedOutput>();
        var codec=new AtomicReference<String>();
        var invitations=new AtomicInteger();
        var pipeline=new SpeechPipeline(List.of(),List.of(),List.of()) {
            @Override public SpeechBackend openBackend(String id,int rate,SpeechBackend.Output output) {
                opened.set((SpeechBackend.TracedOutput)output);
                return new SpeechBackend.MeasuredInput() {
                    @Override public boolean offerInput(long generation,PcmPacket packet) { return false; }
                    @Override public void interrupt(long generation) {}
                    @Override public void close() { opened.get().journal().finish("closed"); }
                };
            }
        };
        startDiagnosticRoute(pipeline,(check,encoding,arrival)->{
            invitations.incrementAndGet();
            codec.set(encoding);
            return journal;
        });
        mediaRuntime.beforeClose=()->mediaRuntime.receivedPackets.set(0);
        String raw="private-peer-dialog";
        try (var peer=client()) {
            send(peer,"INVITE",raw,"1","start","",SDP_OFFER,"9989","9989");
            String tag=toTag(receive(peer,200));
            send(peer,"ACK",raw,"1","ack",tag,"","9989","9989");
            await().atMost(Duration.ofSeconds(2)).until(() ->
                    points(journal).stream().anyMatch(p->"sip_ack".equals(p.get("kind"))));
            assertThat(opened.get().journal()).isSameAs(journal);
            assertThat(codec.get()).isEqualTo("PCMU");
            mediaRuntime.receivedPackets.set(23);
            mediaRuntime.lastOpened.pcmListener.accept(new PcmPacket(new byte[320],8000,System.nanoTime()));
            assertThat(opened.get().offerModelAudio(1,new byte[320],8000,()->{})).isTrue();
            send(peer,"BYE",raw,"2","bye",tag,"","9989","9989");
            receive(peer,200);
            await().atMost(Duration.ofSeconds(2)).until(()->"closed".equals(journal.snapshot().get("status")));
        }
        assertThat(invitations.get()).isOne();
        assertThat(points(journal)).extracting(p->p.get("kind")).containsExactly(
                "sip_invite","sip_setup","media_open","sip_answer","sip_ack","sip_end","audio_quality","media_summary","close");
        var audio=points(journal).stream().filter(p->"audio_quality".equals(p.get("kind"))).findFirst().orElseThrow();
        assertThat(audio.get("data")).isEqualTo(Map.of("outputSamples",160L,"nearFullScale",0L));
        var summary=points(journal).stream().filter(p->"media_summary".equals(p.get("kind"))).findFirst().orElseThrow();
        assertThat(summary.get("data")).isEqualTo(Map.of("rtpReceived",23L,"uplinkFrames",1L,
                "uplinkRejected",1L,"modelFramesQueued",1L,"modelFramesRejected",0L));
        assertThat(mediaRuntime.receivedPackets.get()).isZero();
        assertThat(journal.snapshot().toString()).doesNotContain(raw,"127.0.0.1","m=audio 19000");
    }

    @Test void unavailableDiagnosticsDoNotBlockAnApprovedCall() throws Exception {
        var opened=new AtomicReference<CallJournal>();
        var pipeline=new SpeechPipeline(List.of(),List.of(),List.of()) {
            @Override public SpeechBackend openBackend(String id,int rate,SpeechBackend.Output output) {
                opened.set(((SpeechBackend.TracedOutput) output).journal());
                return SpeechBackend.IDLE;
            }
        };
        var attempts=new AtomicInteger();
        startDiagnosticRoute(pipeline,(check,encoding,arrival)->{
            attempts.incrementAndGet();
            throw new IllegalStateException();
        });
        try (var peer=client()) {
            send(peer,"INVITE","untracked","1","start","",SDP_OFFER,"9989","9989");
            String tag=toTag(receive(peer,200));
            send(peer,"ACK","untracked","1","ack",tag,"","9989","9989");
            send(peer,"BYE","untracked","2","bye",tag,"","9989","9989");
            receive(peer,200);
            await().atMost(Duration.ofSeconds(2)).until(()->mediaRuntime.closeCount.get()==1);
        }
        assertThat(attempts.get()).isOne();
        assertThat(opened.get()).isSameAs(CallJournal.disabled());
    }

    @Test void aFailedMediaOpenCompletesTheUnclaimedJournalWithoutLeakingTheSipId() throws Exception {
        var journal=CallJournal.inMemory();
        var codec=new AtomicReference<String>();
        startDiagnosticRoute(new SpeechPipeline(List.of(),List.of(),List.of()),(check,encoding,arrival)->{
            codec.set(encoding);
            return journal;
        });
        mediaRuntime.beforeOpen=()->{ throw new MediaTransportUnavailableException(); };
        try (var peer=client()) {
            String offer=SDP_OFFER.replace("AVP 8 0 101","AVP 8 101").replace("a=rtpmap:0 PCMU/8000\r\n","");
            send(peer,"INVITE","private-admission-failure","1","start","",offer,"9989","9989");
            receive(peer,503);
            await().atMost(Duration.ofSeconds(2)).until(()->"failed".equals(journal.snapshot().get("status")));
        }
        assertThat(codec.get()).isEqualTo("PCMA");
        assertThat(points(journal)).extracting(p->p.get("kind")).containsExactly(
                "sip_invite","sip_setup","media_open","failed","sip_end","close");
        assertThat(journal.snapshot().toString()).doesNotContain("private-admission-failure","127.0.0.1");
    }

    @Test
    void routesCallsOnOneListenerUsingTheRequestUriAndRejectsUnknownNumbers() throws Exception {
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                null, new GatewayProperties.Agent(16_000, 2_000));
        var routing = new SipRoutingProperties(Map.of(
                "9901", new SipRoutingProperties.Route(SpeechSettings.Mode.EXTERNAL, null, 8_000, null, null),
                "9910", new SipRoutingProperties.Route(SpeechSettings.Mode.STREAMING_CASCADE, null, null, null, null)),
                Map.of());
        server.stop();
        server = new SipUdpServer(sessionManager, properties, routing);
        server.start();

        try (var echo = client(); var cascade = client(); var unknown = client()) {
            send(echo, "INVITE", "echo", "1", "initial", "", SDP_OFFER, "9901", "9900");
            send(cascade, "INVITE", "cascade", "1", "initial", "", SDP_OFFER, "9910", "9900");
            String echoTag = toTag(receive(echo, 200));
            String cascadeTag = toTag(receive(cascade, 200));
            send(echo, "ACK", "echo", "1", "ack", echoTag, "", "9901", "9900");
            send(cascade, "ACK", "cascade", "1", "ack", cascadeTag, "", "9910", "9900");
            send(unknown, "INVITE", "unknown-route", "1", "initial", "", SDP_OFFER, "9999", "9901");
            receive(unknown, 404);

            await().untilAsserted(() -> {
                assertThat(sessionManager.list("echo")).singleElement().satisfies(session -> {
                    assertThat(session.calledNumber()).isEqualTo("9901");
                    assertThat(session.modelSampleRate()).isEqualTo(8_000);
                });
                assertThat(sessionManager.list("cascade")).singleElement().satisfies(session -> {
                    assertThat(session.calledNumber()).isEqualTo("9910");
                    assertThat(session.modelSampleRate()).isEqualTo(16_000);
                });
            });
            assertThat(mediaRuntime.openCount.get()).isEqualTo(2);
            assertThat(sessionManager.list("unknown-route")).isEmpty();
        }
    }

    @Test
    void routedAckPreservesIdleKeepaliveAndInactivityTimeout() throws Exception {
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                null, null);
        var route = new SipRoutingProperties.Route(SpeechSettings.Mode.EXTERNAL, null, null, true, 1);
        var routing = new SipRoutingProperties(Map.of("9901", route), Map.of());
        server.stop();
        server = new SipUdpServer(sessionManager, properties, routing);
        server.start();
        int initialSlots = sessionManager.availableMediaSlots();

        try (var echo = client()) {
            send(echo, "INVITE", "routed-ack", "1", "invite", "", SDP_OFFER, "9901", "9901");
            String tag = toTag(receive(echo, 200));
            assertThat(mediaRuntime.lastOpened.idleKeepalive.get()).isFalse();
            send(echo, "ACK", "routed-ack", "1", "ack", tag, "", "9901", "9901");
            await().atMost(Duration.ofSeconds(2)).until(() -> mediaRuntime.lastOpened.idleKeepalive.get());

            receiveGatewayBye(echo, "routed-ack");
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(sessionManager.list("routed-ack")).isEmpty();
                assertThat(sessionManager.availableMediaSlots()).isEqualTo(initialSlots);
            });
        }
    }

    @Test
    void blockedMediaCloseDoesNotDelayAnotherSipCall() throws Exception {
        var closeStarted = new CountDownLatch(1);
        var releaseClose = new CountDownLatch(1);
        mediaRuntime.beforeClose = () -> {
            closeStarted.countDown();
            try {
                if (!releaseClose.await(8, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test cleanup was not released");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        };
        try (DatagramSocket first = client(); DatagramSocket second = client()) {
            send(first, "INVITE", "slow-close", "1", "initial", "", SDP_OFFER);
            String firstTag = toTag(receive(first, 200));
            send(first, "ACK", "slow-close", "1", "ack", firstTag, "");
            send(first, "BYE", "slow-close", "2", "bye", firstTag, "");
            receive(first, 200);
            assertThat(closeStarted.await(2, TimeUnit.SECONDS)).isTrue();

            mediaRuntime.beforeClose = () -> {};
            send(second, "OPTIONS", "independent-options", "1", "options", "", "");
            assertThat(receive(second, 200)).contains("Allow:");
            send(second, "INVITE", "independent-call", "1", "initial", "", SDP_OFFER);
            String secondTag = toTag(receive(second, 200));
            send(second, "ACK", "independent-call", "1", "ack", secondTag, "");
            send(second, "BYE", "independent-call", "2", "bye", secondTag, "");
            receive(second, 200);
            await().atMost(Duration.ofSeconds(2)).until(() -> mediaRuntime.closeCount.get() == 1);
        } finally {
            releaseClose.countDown();
        }
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(mediaRuntime.closeCount.get()).isEqualTo(2);
            assertThat(sessionManager.list(null)).isEmpty();
        });
    }

    @Test
    void slowSetupDoesNotBlockOptionsByeOrCancel() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (DatagramSocket active = client(); DatagramSocket slow = client()) {
            send(active, "INVITE", "active", "1", "initial", "", SDP_OFFER);
            String sharedTag = toTag(receive(active, 200));
            send(active, "ACK", "active", "1", "ack", sharedTag, "");
            mediaRuntime.beforeOpen = holdOpen(entered, release);

            send(slow, "INVITE", "slow-open", "1", "open", "", SDP_OFFER);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                active.setSoTimeout(100);
                send(active, "OPTIONS", "unrelated-options", "1", "options", "", "");
                receive(active, 200);
                send(active, "BYE", "active", "2", "bye", sharedTag, "");
                receive(active, 200);

                slow.setSoTimeout(100);
                send(slow, "CANCEL", "slow-open", "1", "open", "", "");
                receive(slow, 200);
                String terminated = receive(slow, 487);
                send(slow, "ACK", "slow-open", "1", "open", toTag(terminated), "");
            } finally {
                release.countDown();
            }

            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(mediaRuntime.closeCount.get()).isEqualTo(2);
                assertThat(sessionManager.list(null)).isEmpty();
            });
            assertThatThrownBy(() -> receive(slow, 200)).isInstanceOf(SocketTimeoutException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void signalingOverloadPreservesPendingCancelAndActiveBye() throws Exception {
        restartWithSetup(new SessionSetupProperties(2, 2, 2000, 3000), 2);
        try (DatagramSocket active = client(); DatagramSocket queued = client();
                DatagramSocket options = client(); DatagramSocket rejected = client()) {
            send(active, "INVITE", "active", "1", "init", "", SDP_OFFER);
            String tag = toTag(receive(active, 200));
            send(active, "ACK", "active", "1", "ack", tag, "");
            var executor = signalingExecutor("active");
            await().until(() -> executor.getQueue().size() == 1);
            var release = block(executor);
            try {
                int pending = executor.getQueue().size();
                send(queued, "INVITE", "queued", "1", "init", "", SDP_OFFER);
                send(options, "OPTIONS", "ordinary", "1", "options", "", "");
                await().atMost(Duration.ofSeconds(2)).until(() -> executor.getQueue().size() >= pending + 2);
                send(rejected, "INVITE", "rejected", "1", "init", "", SDP_OFFER);
                send(queued, "CANCEL", "queued", "1", "init", "", "");
                send(active, "BYE", "active", "2", "bye", tag, "");
                await().atMost(Duration.ofSeconds(2)).until(() -> executor.getQueue().size() >= pending + 5);
                for (int index = 0; index < 24; index++) {
                    send(options, "OPTIONS", "discard-" + index, "1", "options", "", "");
                }
                var registry = (SimpleMeterRegistry) ReflectionTestUtils.getField(sessionManager, "registry");
                await().atMost(Duration.ofSeconds(2)).until(() -> {
                    var dropped = registry.find("speech.gateway.sip.unavailable")
                            .tag("reason", "signaling_queue_full").counter();
                    return dropped != null && dropped.count() == 24;
                });
                // UDP ingress handles the flood while the same signaling shard stays blocked.
                var shard = ((List<?>) ReflectionTestUtils.getField(sipRuntime(), "shards")).get(0);
                var reserve = (java.util.concurrent.Semaphore) ReflectionTestUtils.getField(shard, "inDialog");
                assertThat(reserve.availablePermits()).isZero();
                assertThat(executor.getQueue()).hasSize(pending + 5);
            } finally {
                release.countDown();
            }
            assertThat(receive(rejected, 503)).contains("CSeq: 1 INVITE");
            assertThat(receive(queued, 200)).contains("CSeq: 1 CANCEL");
            assertThat(receive(queued, 487)).contains("CSeq: 1 INVITE");
            assertThat(receive(active, 200)).contains("CSeq: 2 BYE");
            assertThat(receive(options, 200)).contains("Call-ID: ordinary");
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.list(null).isEmpty());
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
        }
    }

    @Test
    void sipAnswerDeadlineIncludesTimeInReceiveQueue() throws Exception {
        restartWithSetup(new SessionSetupProperties(1, 1, 100, 200), 4);
        var executor = signalingExecutor("old-invite");
        var release = block(executor);
        try (DatagramSocket client = client()) {
            try {
                send(client, "INVITE", "old-invite", "1", "init", "", SDP_OFFER);
                await().atMost(Duration.ofSeconds(2)).until(() -> !executor.getQueue().isEmpty());
                Thread.sleep(240);
            } finally {
                release.countDown();
            }
            String response = receive(client, 503);
            send(client, "ACK", "old-invite", "1", "init", toTag(response), "");
            assertThat(mediaRuntime.openCount.get()).isZero();
            assertThat(sessionManager.findByCallId("old-invite")).isEmpty();
        }
    }

    @Test
    void localSetupDeadlineRefusesCallAndClosesLateMedia() throws Exception {
        restartWithSetup(new SessionSetupProperties(1, 1, 350, 1000));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mediaRuntime.beforeOpen = holdOpen(entered, release);
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "open-timeout", "1", "invite", "", SDP_OFFER);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                String unavailable = receive(client, 503);
                send(client, "ACK", "open-timeout", "1", "invite", toTag(unavailable), "");
                assertThat(sessionManager.findByCallId("open-timeout")).isEmpty();
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(2)).until(() -> mediaRuntime.closeCount.get() == 1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void boundedSetupQueueRejectsThirdCallAndQueuedCancelFreesSpace() throws Exception {
        restartWithSetup(new SessionSetupProperties(1, 1, 2000, 3000));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mediaRuntime.beforeOpen = holdOpen(entered, release);
        try (DatagramSocket first = client(); DatagramSocket queued = client(); DatagramSocket third = client()) {
            send(first, "INVITE", "busy-worker", "1", "first", "", SDP_OFFER);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            send(queued, "INVITE", "waiting-job", "1", "queued", "", SDP_OFFER);
            receive(queued, 100);
            send(third, "INVITE", "rejected", "1", "third", "", SDP_OFFER);
            String unavailable = receive(third, 503);
            send(third, "ACK", "rejected", "1", "third", toTag(unavailable), "");
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);

            send(queued, "CANCEL", "waiting-job", "1", "queued", "", "");
            receive(queued, 200);
            send(queued, "ACK", "waiting-job", "1", "queued", toTag(receive(queued, 487)), "");
            mediaRuntime.beforeOpen = () -> {};
            var next = CompletableFuture.supplyAsync(
                    () -> sessionManager.create(manualSession("rest-next", "after-cancel")));
            release.countDown();
            assertThat(next.get(2, TimeUnit.SECONDS).callId()).isEqualTo("after-cancel");
            assertThat(mediaRuntime.openCount.get()).isEqualTo(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void restRequestsSharePendingCallAndSipCannotTakeItOver() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mediaRuntime.beforeOpen = holdOpen(entered, release);
        var first = CompletableFuture.supplyAsync(
                () -> sessionManager.create(manualSession("rest-first", "pending-rest")));
        try (DatagramSocket sip = client()) {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> sessionManager.create(manualSession("rest-follower", "pending-rest")))
                    .isInstanceOf(com.remond.speechgateway.service.SessionConflictException.class);
            var follower = CompletableFuture.supplyAsync(
                    () -> sessionManager.create(manualSession("rest-first", "pending-rest")));
            send(sip, "INVITE", "pending-rest", "1", "invite", "", SDP_OFFER);
            String refused = receive(sip, 503);
            send(sip, "ACK", "pending-rest", "1", "invite", toTag(refused), "");
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
            release.countDown();
            assertThat(follower.get(2, TimeUnit.SECONDS)).isSameAs(first.get(2, TimeUnit.SECONDS));
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void releasesTransportQuotaAndKeepsClosingIdentityWhenBothBusinessWorkersBlock() throws Exception {
        server.stop();
        sessionManager.closeAll();
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 40000, 40003, 50, 30), null);
        var businessEntered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var registry = new SimpleMeterRegistry();
        var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override public SpeechBackend openBackend(String id, int rate, SpeechBackend.Output output) {
                if (!id.startsWith("blocked-")) {
                    return SpeechBackend.IDLE;
                }
                return new SpeechBackend() {
                    @Override public void accept(long generation, PcmPacket packet) {}
                    @Override public void interrupt(long generation) {}
                    @Override public void close() { holdOpen(businessEntered, release).run(); }
                };
            }
        };
        sessionManager = new SessionManager(mediaRuntime, pipeline, properties, registry);
        server = new SipUdpServer(sessionManager, properties);
        server.start();

        var first = sessionManager.create(manualSession("blocked-first", "blocked-first"));
        var second = sessionManager.create(manualSession("blocked-second", "blocked-second"));
        var closeOne = CompletableFuture.supplyAsync(() -> sessionManager.close(first.id()));
        var closeTwo = CompletableFuture.supplyAsync(() -> sessionManager.close(second.id()));
        try (DatagramSocket sip = client()) {
            assertThat(businessEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(sessionManager.availableMediaSlots()).isEqualTo(2);
            assertThat(closeOne).isNotDone();
            assertThat(closeTwo).isNotDone();
            assertThatThrownBy(() -> sessionManager.create(manualSession(first.id(), first.callId())))
                    .isInstanceOf(SessionSetupException.class).hasMessage("session_closing");

            send(sip, "INVITE", "healthy-third", "1", "invite", "", SDP_OFFER);
            String tag = toTag(receive(sip, 200));
            send(sip, "ACK", "healthy-third", "1", "ack", tag, "");
            send(sip, "BYE", "healthy-third", "2", "bye", tag, "");
            receive(sip, 200);
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.availableMediaSlots() == 2);
            await().atMost(Duration.ofSeconds(4)).until(() ->
                    registry.counter("speech.gateway.cleanup.overdue", "phase", "business").count() >= 2);
        } finally {
            release.countDown();
        }
        assertThat(closeOne.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(closeTwo.get(2, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(2)).until(() ->
                registry.get("speech.gateway.cleanup.business.pending").gauge().value() == 0);
    }

    @Test
    void completedBusinessFailuresReleaseSessionAndSipAdmission() throws Exception {
        var registry = new SimpleMeterRegistry();
        var failBusinessClose = new AtomicBoolean(true);
        var failure = new IllegalStateException("injected model cleanup failure");
        var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override public SpeechBackend openBackend(String id, int rate, SpeechBackend.Output output) {
                return new SpeechBackend() {
                    @Override public void accept(long generation, PcmPacket packet) {}
                    @Override public void interrupt(long generation) {}
                    @Override public void close() {
                        if (failBusinessClose.get()) {
                            throw failure;
                        }
                    }
                };
            }
        };
        restartWithTwoMediaSlots(pipeline, registry);

        // At two media slots the session-record limit is 34. More failures must not exhaust it.
        for (int index = 0; index < 40; index++) {
            String id = "failed-business-" + index;
            sessionManager.create(manualSession(id, id));
            assertThatThrownBy(() -> sessionManager.close(id))
                    .isInstanceOf(CompletionException.class).hasCause(failure);
        }
        assertThat(registry.counter("speech.gateway.cleanup.failed").count()).isEqualTo(40);
        assertThat(mediaRuntime.closeCount.get()).isEqualTo(40);
        assertThat(sessionManager.availableMediaSlots()).isEqualTo(2);
        assertThat(sessionManager.hasAdmissionCapacity()).isTrue();
        assertThat(sessionManager.list(null)).isEmpty();

        try (DatagramSocket sip = client()) {
            send(sip, "INVITE", "failed-sip-close", "1", "initial", "", SDP_OFFER);
            String tag = toTag(receive(sip, 200));
            send(sip, "ACK", "failed-sip-close", "1", "ack", tag, "");
            send(sip, "BYE", "failed-sip-close", "2", "bye", tag, "");
            receive(sip, 200);
            await().atMost(Duration.ofSeconds(2)).until(() ->
                    registry.counter("speech.gateway.cleanup.failed").count() == 41);

            failBusinessClose.set(false);
            var reused = sessionManager.create(manualSession("failed-business-0", "failed-business-0"));
            assertThat(sessionManager.close(reused.id())).isTrue();
            send(sip, "INVITE", "failed-sip-close", "3", "retry", "", SDP_OFFER);
            String nextTag = toTag(receive(sip, 200));
            send(sip, "ACK", "failed-sip-close", "3", "retry-ack", nextTag, "");
            send(sip, "BYE", "failed-sip-close", "4", "retry-bye", nextTag, "");
            receive(sip, 200);
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.availableMediaSlots() == 2);
        }
    }

    @Test
    void failedMediaCloseRetainsItsSlotAndIdentity() throws Exception {
        var registry = new SimpleMeterRegistry();
        restartWithTwoMediaSlots(new SpeechPipeline(List.of(), List.of(), List.of()), registry);
        var failure = new IllegalStateException("injected transport cleanup failure");
        mediaRuntime.beforeClose = () -> { throw failure; };
        var failed = sessionManager.create(manualSession("failed-media", "failed-media-call"));
        assertThatThrownBy(() -> sessionManager.close(failed.id()))
                .isInstanceOf(CompletionException.class).hasCause(failure);
        assertThat(sessionManager.availableMediaSlots()).isEqualTo(1);
        assertThatThrownBy(() -> sessionManager.create(manualSession("other-id", "failed-media-call")))
                .isInstanceOf(SessionSetupException.class).hasMessage("session_closing");
        assertThatThrownBy(() -> sessionManager.create(manualSession("failed-media", "other-call")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("session id 已存在");

        mediaRuntime.beforeClose = () -> {};
        var healthy = sessionManager.create(manualSession("healthy-media", "healthy-media"));
        assertThatThrownBy(() -> sessionManager.create(manualSession("excess-media", "excess-media")))
                .isInstanceOf(SessionSetupException.class).hasMessage("media_capacity");
        assertThat(sessionManager.close(healthy.id())).isTrue();
        assertThat(sessionManager.availableMediaSlots()).isEqualTo(1);
    }

    private void restartWithTwoMediaSlots(SpeechPipeline pipeline, SimpleMeterRegistry registry) {
        server.stop();
        sessionManager.closeAll();
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 40000, 40003, 50, 30), null);
        sessionManager = new SessionManager(mediaRuntime, pipeline, properties, registry);
        server = new SipUdpServer(sessionManager, properties);
        server.start();
    }

    @Test
    void sharedPortQuotaCountsBothSipAndRestUntilMediaCloses() throws Exception {
        server.stop();
        sessionManager.closeAll();
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 40000, 40003, 50, 30),
                new GatewayProperties.Agent(16000, 2000));
        var registry = new SimpleMeterRegistry();
        sessionManager = new SessionManager(mediaRuntime, new SpeechPipeline(List.of(), List.of(), List.of()),
                properties, registry);
        server = new SipUdpServer(sessionManager, properties);
        server.start();

        var closing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        mediaRuntime.beforeClose = holdOpen(closing, release);
        try (DatagramSocket sip = client()) {
            sessionManager.create(manualSession("manual-mixed", "manual-mixed"));
            send(sip, "INVITE", "sip-slot", "1", "invite", "", SDP_OFFER);
            String tag = toTag(receive(sip, 200));
            send(sip, "ACK", "sip-slot", "1", "ack", tag, "");
            send(sip, "BYE", "sip-slot", "2", "bye", tag, "");
            receive(sip, 200);
            assertThat(closing.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> sessionManager.create(manualSession("over-capacity", "over-capacity")))
                    .isInstanceOf(SessionSetupException.class).hasMessage("media_capacity");
            mediaRuntime.beforeClose = () -> {};
            release.countDown();
            await().atMost(Duration.ofSeconds(2))
                    .until(() -> registry.get("speech.gateway.media.slots.used").gauge().value() == 1);
            sessionManager.create(manualSession("new-slot", "new-slot"));
            assertThat(registry.get("speech.gateway.media.slots.used").gauge().value()).isEqualTo(2);
        } finally {
            release.countDown();
        }
    }

    private void restartWithSetup(SessionSetupProperties setup) {
        restartWithSetup(setup, 128, 4);
    }

    private void restartWithSetup(SessionSetupProperties setup, int backlog) {
        restartWithSetup(setup, backlog, 1);
    }

    private void restartWithSetup(SessionSetupProperties setup, int backlog, int shards) {
        server.stop();
        sessionManager.closeAll();
        var properties = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1", 0, shards),
                null, new GatewayProperties.Agent(16_000, 2_000));
        sessionManager = new SessionManager(mediaRuntime, new SpeechPipeline(List.of(), List.of(), List.of()),
                properties, new SimpleMeterRegistry(), setup);
        server = new SipUdpServer(sessionManager, properties, SipRoutingProperties.DISABLED, backlog);
        server.start();
    }

    private static Runnable holdOpen(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test open was not released");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        };
    }

    @Test
    void dialogAckAndByeAllocateAndCloseExactlyOneMediaSession() throws Exception {
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "establish", "1", "initial", "", SDP_OFFER);
            String accepted = receive(client, 200);
            assertThat(accepted).contains("m=audio 40000 RTP/AVP 0 101");
            String tag = toTag(accepted);
            send(client, "ACK", "establish", "1", "ack", tag, "");
            send(client, "BYE", "establish", "2", "bye", tag, "");
            receive(client, 200);
            for (int i = 0; i < 50 && mediaRuntime.closeCount.get() == 0; i++) {
                Thread.sleep(10);
            }
            assertThat(mediaRuntime.closeCount.get()).isEqualTo(1);
        }
        assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
        assertThat(sessionManager.list(null)).isEmpty();
    }

    @Test
    void blockedSipShardDoesNotDelayAnotherDialogOnTheSameUdpPort() throws Exception {
        String blockedCall = "shard-a";
        String independentCall = "shard-b";
        var shards = (List<?>) ReflectionTestUtils.getField(sipRuntime(), "shards");
        int blockedIndex = Math.floorMod(blockedCall.hashCode(), shards.size());
        assertThat(Math.floorMod(independentCall.hashCode(), shards.size())).isNotEqualTo(blockedIndex);
        var executor = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(shards.get(blockedIndex), "executor");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (DatagramSocket first = client(); DatagramSocket second = client()) {
            send(first, "INVITE", blockedCall, "1", "init", "", SDP_OFFER);
            var firstTag = toTag(receive(first, 200));
            send(first, "ACK", blockedCall, "1", "ack", firstTag, "");
            executor.execute(() -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                send(first, "BYE", blockedCall, "2", "bye", firstTag, "");
                send(second, "INVITE", independentCall, "1", "init", "", SDP_OFFER);
                var secondTag = toTag(receive(second, 200));
                send(second, "ACK", independentCall, "1", "ack", secondTag, "");
                send(second, "BYE", independentCall, "2", "bye", secondTag, "");
                assertThat(receive(second, 200)).contains("CSeq: 2 BYE");
                assertThat(sessionManager.findByCallId(blockedCall)).isPresent();
            } finally {
                release.countDown();
            }
            String response = receive(first, 200);
            // A pending INVITE retransmission may precede the BYE reply if the ACK queued behind the latch.
            if (response.contains("CSeq: 1 INVITE")) {
                response = receive(first, 200);
            }
            assertThat(response).contains("CSeq: 2 BYE");
            await().atMost(Duration.ofSeconds(2)).until(() -> mediaRuntime.closeCount.get() == 2);
        }
    }

    @Test
    void inviteRetransmissionKeepsOneTransactionAndMediaSession() throws Exception {
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "retransmit", "1", "init", "", SDP_OFFER);
            String accepted = receive(client, 200);
            send(client, "INVITE", "retransmit", "1", "init", "", SDP_OFFER);
            String retransmitted = receive(client, 200);
            assertThat(toTag(retransmitted)).isEqualTo(toTag(accepted));
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
            send(client, "ACK", "retransmit", "1", "ack", toTag(accepted), "");
            send(client, "BYE", "retransmit", "2", "bye", toTag(accepted), "");
            assertThat(receive(client, 200)).contains("CSeq: 2 BYE");
        }
    }

    @Test
    void sharedUdpRecoversTheSamePortWhileFirstSignalingShardIsBlocked() throws Exception {
        String firstShardCall = "recover-a";
        assertThat(Math.floorMod(firstShardCall.hashCode(), 4)).isZero();
        var executor = signalingExecutor(firstShardCall);
        var release = block(executor);
        int port = server.boundPort();
        try (DatagramSocket client = client()) {
            sipSocket().close();
            assertThat(server.isRunning()).isFalse();
            await().atMost(Duration.ofSeconds(4)).until(server::isRunning);
            assertThat(server.boundPort()).isEqualTo(port);

            // Shards other than zero can handle requests before the stalled shard resumes.
            for (String callId : List.of("recover-b", "recover-c", "recover-d")) {
                send(client, "OPTIONS", callId, "1", "options", "", "");
                assertThat(receive(client, 200)).contains("Call-ID: " + callId);
            }
            assertThat(release.getCount()).isEqualTo(1);
            release.countDown();
            send(client, "OPTIONS", firstShardCall, "1", "options", "", "");
            assertThat(receive(client, 200)).contains("Call-ID: " + firstShardCall);
        } finally {
            release.countDown();
        }
    }

    @Test
    void stopAnswersQueuedByeAndRejectsQueuedNewInviteBeforeClosingThePort() throws Exception {
        String active = "drain-a";
        String newCall = "drain-e";
        var executor = signalingExecutor(active);
        assertThat(signalingExecutor(newCall)).isSameAs(executor);
        try (DatagramSocket first = client(); DatagramSocket second = client()) {
            send(first, "INVITE", active, "1", "init", "", SDP_OFFER);
            var tag = toTag(receive(first, 200));
            send(first, "ACK", active, "1", "ack", tag, "");
            await().atMost(Duration.ofSeconds(2)).until(() -> executor.getQueue().size() == 1);

            var release = block(executor);
            var stopper = new Thread(server::stop, "sip-test-stop");
            try {
                int pending = executor.getQueue().size();
                send(first, "BYE", active, "2", "bye", tag, "");
                send(second, "INVITE", newCall, "1", "init", "", SDP_OFFER);
                await().atMost(Duration.ofSeconds(2)).until(() -> executor.getQueue().size() >= pending + 2);
                stopper.start();
                await().atMost(Duration.ofSeconds(2)).until(() -> !server.isRunning()
                        && executor.getQueue().size() >= pending + 3);
            } finally {
                release.countDown();
                stopper.join(6000);
            }
            assertThat(stopper.isAlive()).isFalse();
            String bye = receive(first, 200);
            if (bye.contains("CSeq: 1 INVITE")) {
                bye = receive(first, 200);
            }
            assertThat(bye).contains("CSeq: 2 BYE");
            assertThat(receive(second, 503)).contains("CSeq: 1 INVITE");
            await().atMost(Duration.ofSeconds(2)).until(() -> mediaRuntime.closeCount.get() == 1);
            assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
        }
    }

    @Test
    void stopCancelsPendingRebindAndAllowsImmediateSamePortRestart() throws Exception {
        int port = server.boundPort();
        server.stop();
        server = new SipUdpServer(sessionManager, new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", port, "127.0.0.1"), null, null));
        server.start();
        var transport = ReflectionTestUtils.getField(sipRuntime(), "udp");
        var recovery = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(transport, "recoveryExecutor");
        sipSocket().close();
        await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofMillis(750))
                .until(() -> recovery.getQueue().size() == 1);
        server.stop();
        assertThat(recovery.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
        assertThat(recovery.getQueue()).isEmpty();
        try (DatagramSocket client = client()) {
            server.start();
            assertThat(server.boundPort()).isEqualTo(port);
            send(client, "OPTIONS", "same-port", "1", "options", "", "");
            assertThat(receive(client, 200)).contains("Call-ID: same-port");
        }
    }

    @Test
    void interruptedStopFreesSocketEvenWhileAShardStillNeedsCleanup() throws Exception {
        var executor = signalingExecutor("interrupted");
        int port = server.boundPort();
        var release = block(executor);
        var interruptRestored = new AtomicBoolean();
        var stopper = new Thread(() -> {
            server.stop();
            interruptRestored.set(Thread.currentThread().isInterrupted());
        }, "sip-test-interrupted-stop");
        try {
            stopper.start();
            await().atMost(Duration.ofSeconds(2)).until(() -> !server.isRunning() && !executor.getQueue().isEmpty());
            stopper.interrupt();
            stopper.join(2000);
            assertThat(stopper.isAlive()).isFalse();
            assertThat(interruptRestored).isTrue();
            try (var rebound = new DatagramSocket(port, InetAddress.getLoopbackAddress())) {
                assertThat(rebound.isBound()).isTrue();
            }
            assertThatThrownBy(server::start).hasMessageContaining("shutdown is still in progress");
        } finally {
            release.countDown();
            stopper.join(6000);
        }
        assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(2)).until(() -> {
            try {
                server.start();
                return true;
            } catch (IllegalStateException finishingShutdown) {
                return false;
            }
        });
        assertThat(server.isRunning()).isTrue();
    }

    private ScheduledThreadPoolExecutor signalingExecutor(String callId) {
        var shards = (List<?>) ReflectionTestUtils.getField(sipRuntime(), "shards");
        int index = Math.floorMod(callId.hashCode(), shards.size());
        return (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(shards.get(index), "executor");
    }

    private static CountDownLatch block(ScheduledThreadPoolExecutor executor) throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        executor.execute(() -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        return release;
    }

    private UdpSocket sipSocket() {
        var transport = ReflectionTestUtils.getField(sipRuntime(), "udp");
        return (UdpSocket) ReflectionTestUtils.getField(transport, "socket");
    }

    private Object sipRuntime() {
        return ReflectionTestUtils.getField(server, "runtime");
    }

    @Test
    void callWithRtpRemainsOpenAndEndsWhenThePeerStopsSending() throws Exception {
        server.stop();
        server = new SipUdpServer(sessionManager, new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 40000, 40199, 50, 1), null));
        server.start();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "rtp-idle", "1", "initial", "", SDP_OFFER);
            send(client, "ACK", "rtp-idle", "1", "ack", toTag(receive(client, 200)), "");
            await().pollInterval(Duration.ofMillis(50)).during(Duration.ofMillis(1250))
                    .atMost(Duration.ofSeconds(3)).until(() -> {
                        mediaRuntime.receivedPackets.incrementAndGet();
                        return sessionManager.findByCallId("rtp-idle").isPresent();
                    });
            receiveGatewayBye(client, "rtp-idle");
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(mediaRuntime.closeCount.get()).isEqualTo(1);
                assertThat(sessionManager.list(null)).isEmpty();
            });
        }
    }

    @Test
    void deletingSipMediaEndsTheDialogWithoutClosingItsReplacement() throws Exception {
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "admin-close", "1", "initial", "", SDP_OFFER);
            send(client, "ACK", "admin-close", "1", "ack", toTag(receive(client, 200)), "");
            String sessionId = sessionManager.findByCallId("admin-close").orElseThrow().id();
            assertThat(sessionManager.close(sessionId)).isTrue();
            var replacement = sessionManager.create(manualSession(sessionId, "admin-close"));
            receiveGatewayBye(client, "admin-close");
            assertThat(sessionManager.require(sessionId)).isSameAs(replacement);
            assertThat(mediaRuntime.closeCount.get()).isEqualTo(1);
        }
    }

    @Test
    void inviteCannotReuseAnExistingManualMediaSession() throws Exception {
        var manual = sessionManager.create(manualSession("manual-media", "shared-call-id"));
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "shared-call-id", "1", "initial", "", SDP_OFFER);
            send(client, "ACK", "shared-call-id", "1", "initial", toTag(receive(client, 503)), "");
        }
        assertThat(sessionManager.findByCallId("shared-call-id")).containsSame(manual);
        assertThat(mediaRuntime.openCount.get()).isEqualTo(1);
        assertThat(mediaRuntime.closeCount.get()).isZero();
    }

    private static SessionCreateCommand manualSession(String id, String callId) {
        return new SessionCreateCommand(id, callId, "127.0.0.1:19000", Codec.PCMU, 16000, SDP_OFFER);
    }

    private static void receiveGatewayBye(DatagramSocket client, String callId) throws Exception {
        byte[] buffer = new byte[8192];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        client.receive(packet);
        assertThat(new String(buffer, 0, packet.getLength(), StandardCharsets.US_ASCII))
                .startsWith("BYE ").contains("Call-ID: " + callId);
    }

    @Test
    void cancelBeforeAnswerTerminatesInviteWithoutAllocatingMedia() throws Exception {
        server.stop();
        GatewayProperties config = new GatewayProperties(new GatewayProperties.Sip(
                "127.0.0.1", 0, "127.0.0.1", 700), null, null);
        server = new SipUdpServer(sessionManager, config);
        server.start();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "cancel", "1", "match", "", SDP_OFFER);
            receive(client, 100);
            send(client, "CANCEL", "cancel", "1", "match", "", "");
            receive(client, 200);
            String terminated = receive(client, 487);
            send(client, "ACK", "cancel", "1", "match", toTag(terminated), "");
        }
        assertThat(sessionManager.list(null)).isEmpty();
        assertThat(mediaRuntime.openCount.get()).isZero();
    }

    @Test
    void connectingModelDelaysSipAnswerAndTerminalDisconnectEndsTheCall() throws Exception {
        var speech = startWithConnectingBackend();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "speech-ready", "1", "init", "", SDP_OFFER);
            receive(client, 100);
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.findByCallId("speech-ready").isPresent());
            client.setSoTimeout(160);
            assertThatThrownBy(() -> receive(client, 200)).isInstanceOf(SocketTimeoutException.class);
            client.setSoTimeout(3000);
            speech.set(SpeechStatus.READY);
            String accepted = receive(client, 200);
            send(client, "ACK", "speech-ready", "1", "ack", toTag(accepted), "");
            speech.set(SpeechStatus.unavailable("model_connection_closed"));
            receiveGatewayBye(client, "speech-ready");
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.list(null).isEmpty());
        }
    }

    @Test
    void terminalSetupFailureRejectsSipInviteBeforeAnswer() throws Exception {
        var speech = startWithConnectingBackend();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "speech-503", "1", "init", "", SDP_OFFER);
            receive(client, 100);
            speech.set(SpeechStatus.unavailable("model_connection_failed"));
            String refused = receive(client, 503);
            send(client, "ACK", "speech-503", "1", "init", toTag(refused), "");
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(sessionManager.list(null)).isEmpty();
                assertThat(mediaRuntime.closeCount.get()).isEqualTo(1);
            });
        }
    }

    @Test
    void cancellingWhileModelConnectsReleasesThePendingSession() throws Exception {
        var speech = startWithConnectingBackend();
        try (DatagramSocket client = client()) {
            send(client, "INVITE", "speech-cancel", "1", "init", "", SDP_OFFER);
            receive(client, 100);
            await().atMost(Duration.ofSeconds(2)).until(() -> sessionManager.findByCallId("speech-cancel").isPresent());
            send(client, "CANCEL", "speech-cancel", "1", "init", "", "");
            receive(client, 200);
            String refused = receive(client, 487);
            send(client, "ACK", "speech-cancel", "1", "init", toTag(refused), "");
            speech.set(SpeechStatus.READY);
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(sessionManager.list(null)).isEmpty();
                assertThat(mediaRuntime.closeCount.get()).isEqualTo(1);
            });
        }
    }

    private AtomicReference<SpeechStatus> startWithConnectingBackend() {
        server.stop();
        var speech = new AtomicReference<>(SpeechStatus.CONNECTING);
        GatewayProperties properties = new GatewayProperties(
                new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"), null, null);
        SpeechPipeline pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
            @Override
            public SpeechBackend openBackend(String sessionId, int sampleRate, SpeechBackend.Output output) {
                return new SpeechBackend() {
                    @Override public void accept(long generation, PcmPacket packet) {}
                    @Override public void interrupt(long generation) {}
                    @Override public void close() {}
                    @Override public SpeechStatus status() { return speech.get(); }
                };
            }
        };
        sessionManager = new SessionManager(mediaRuntime, pipeline, properties, new SimpleMeterRegistry());
        server = new SipUdpServer(sessionManager, properties);
        server.start();
        return speech;
    }

    private DatagramSocket client() throws SocketException {
        DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        socket.setSoTimeout(3000);
        return socket;
    }

    private void send(DatagramSocket client, String method, String callId, String cseq, String branch,
            String toTag, String body) throws Exception {
        send(client, method, callId, cseq, branch, toTag, body, "speech", "speech");
    }

    private void send(DatagramSocket client, String method, String callId, String cseq, String branch,
            String toTag, String body, String calledNumber, String toUser) throws Exception {
        String target = "sip:" + calledNumber + "@127.0.0.1:" + server.boundPort();
        String to = "sip:" + toUser + "@127.0.0.1:" + server.boundPort();
        String caller = "sip:1000@127.0.0.1:" + client.getLocalPort();
        byte[] bytes = (method + " " + target + " SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:" + client.getLocalPort() + ";rport;branch=z9hG4bK-" + callId + "-" + branch + "\r\n"
                + "From: <" + caller + ">;tag=caller\r\n"
                + "To: <" + to + ">" + toTag + "\r\n"
                + "Call-ID: " + callId + "\r\n"
                + "CSeq: " + cseq + " " + method + "\r\n"
                + "Max-Forwards: 70\r\n"
                + "Contact: <" + caller + ">\r\n"
                + (body.isEmpty() ? "" : "Content-Type: application/sdp\r\n")
                + "Content-Length: " + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII);
        client.send(new DatagramPacket(bytes, bytes.length, InetAddress.getLoopbackAddress(), server.boundPort()));
    }

    private static String receive(DatagramSocket client, int status) throws Exception {
        byte[] bytes = new byte[8192];
        DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
        for (int i = 0; i < 8; i++) {
            client.receive(packet);
            String response = new String(bytes, 0, packet.getLength(), StandardCharsets.US_ASCII);
            if (status != 100 && response.startsWith("SIP/2.0 100 ")) {
                packet.setLength(bytes.length);
                continue;
            }
            assertThat(response).startsWith("SIP/2.0 " + status + " ");
            return response;
        }
        throw new AssertionError("Did not receive SIP status " + status);
    }

    private static String toTag(String message) {
        return message.lines().filter(line -> line.regionMatches(true, 0, "To:", 0, 3))
                .map(line -> line.substring(line.indexOf(";tag="))).findFirst().orElseThrow();
    }

    private static boolean causedByDeniedUdpBind(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SocketException && "Operation not permitted".equals(current.getMessage())) {
                return true;
            }
        }
        return false;
    }

    private static final class TrackingMediaRuntime implements MediaRuntimePort {
        private final AtomicInteger openCount = new AtomicInteger();
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicInteger receivedPackets = new AtomicInteger();
        private volatile TrackingMediaSession lastOpened;
        private volatile Runnable beforeOpen = () -> {};
        private volatile Runnable beforeClose = () -> {};

        @Override
        public MediaSessionPort open(MediaSessionSpec specification) {
            openCount.incrementAndGet();
            beforeOpen.run();
            lastOpened = new TrackingMediaSession(closeCount, receivedPackets, beforeClose);
            return lastOpened;
        }
    }

    private static final class TrackingMediaSession implements MediaSessionPort {
        private final AtomicInteger closeCount;
        private final AtomicInteger receivedPackets;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean idleKeepalive = new AtomicBoolean();
        private final Runnable beforeClose;
        private volatile Consumer<PcmPacket> pcmListener;

        private TrackingMediaSession(AtomicInteger closeCount, AtomicInteger receivedPackets, Runnable beforeClose) {
            this.closeCount = closeCount;
            this.receivedPackets = receivedPackets;
            this.beforeClose = beforeClose;
        }

        @Override
        public void enableIdleKeepalive() {
            idleKeepalive.set(true);
        }

        @Override
        public void dispatchSipAnswer(Runnable callback) {
            CompletableFuture.runAsync(callback);
        }

        @Override
        public String localRtpAddress() {
            return "127.0.0.1:40000";
        }

        @Override
        public String sdpAnswer() {
            return SDP_ANSWER;
        }

        @Override
        public long receivedRtpPackets() {
            return receivedPackets.get();
        }

        @Override
        public void setPcmListener(Consumer<PcmPacket> listener) {
            pcmListener = listener;
        }

        @Override
        public void setDtmfListener(Consumer<DtmfPacket> listener) {
        }

        @Override
        public boolean offerPcm(long generation, byte[] pcm8kFrame) {
            return !closed.get();
        }

        @Override
        public void advanceGeneration(long generation) {
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                beforeClose.run();
                closeCount.incrementAndGet();
            }
        }
    }
}
