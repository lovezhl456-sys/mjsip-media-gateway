package com.remond.speechgateway.service;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.SessionSetupProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.operations.CallDesk;
import com.remond.speechgateway.operations.PromptLibrary;
import com.remond.speechgateway.operations.TraceHub;
import com.remond.speechgateway.provider.AsrProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionLifecycleTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Map<String, ControlledMediaPort> ports = new ConcurrentHashMap<>();
    private final Map<String, Integer> received = new ConcurrentHashMap<>();
    private final ControlledMediaPort probe = new ControlledMediaPort();
    private SessionManager sessions;
    private final CountDownLatch opening = new CountDownLatch(1);
    private final CountDownLatch allowOpen = new CountDownLatch(1);
    private TraceHub trace;
    private CallDesk desk;

    @BeforeEach void setUp(@TempDir Path storage) throws Exception {
        var props = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 5060, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 42000, 42006, 50, 30),
                new GatewayProperties.Agent(16000, 2000));
        AsrProvider observer = (id, gen, packet) -> received.merge(id, 1, Integer::sum);
        var pipeline = new SpeechPipeline(List.of(observer), List.of(), List.of());
        sessions = new SessionManager(spec -> {
            if (spec.sessionId().equals("building")) {
                opening.countDown();
                try { assertThat(allowOpen.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            }
            if (spec.webRtc() != null) return probe;
            return ports.computeIfAbsent(spec.sessionId(), ignored -> new ControlledMediaPort());
        }, pipeline, props, registry, new SessionSetupProperties(1, 4, 10000, 15000));
        trace = new TraceHub(storage.toString(), new ObjectMapper());
        desk = new CallDesk(sessions, Optional.empty(), trace, new PromptLibrary(""));
    }

    @AfterEach void tearDown() {
        allowOpen.countDown();
        desk.close();
        try { sessions.stop(); }
        finally { trace.close(); registry.close(); }
    }

    private SessionCreateCommand request(String id) {
        return new SessionCreateCommand(id, id, "127.0.0.1:43000", Codec.PCMU, 16000, "v=0\r\n");
    }

    private GatewaySession create(String id) {
        var call = sessions.create(request(id));
        call.observe(trace.attach(id, null, "udp", id), true);
        call.onSipAnswered(false);
        return call;
    }

    private CallDesk.Target target(GatewaySession call) {
        return new CallDesk.Target(call.trace().rootId(), call.trace().name(),
                call.controls().revision(), call.generation());
    }

    private CallDesk.Result command(String action, GatewaySession a, GatewaySession b, String link) {
        return desk.execute(new CallDesk.Command(UUID.randomUUID().toString(), action, target(a),
                System.currentTimeMillis()+12000, null, null, null, null, null, null,
                target(b), link, "resumeBoth"));
    }

    @ParameterizedTest
    @ValueSource(ints={1, 2, 3, 4})
    void eitherLegLeavingDuringHoldOrBindCannotStrandTheSurvivor(int step) {
        GatewaySession a = create("a"), b = create("b");
        var survivor = step % 2 == 0 ? b : a;
        var other = survivor == a ? b : a;
        long stale = System.nanoTime();
        var port = ports.get(survivor.id());
        var count = new AtomicInteger();
        port.onCut = () -> {
            if (count.incrementAndGet() == (step+1)/2) assertThat(sessions.close(other.id())).isTrue();
        };
        assertThat(command("bridge", a, b, null).state()).isEqualTo("rejected");
        assertThat(survivor.controls().mode()).isEqualTo("active");
        assertThat(survivor.bridgeId()).isEmpty();
        for (var leg : List.of(a, b)) {
            var failures = trace.trace(leg.trace().rootId()).events().stream()
                    .filter(event -> event.state().equals("rollback")).toList();
            assertThat(failures).hasSize(1);
            var evidence = failures.getFirst().fields();
            assertThat(evidence).containsEntry("failedRoot", other.trace().rootId())
                    .containsEntry("failedLeg", other.trace().name()).containsEntry("restored", false)
                    .containsEntry("reason", "leg_gone");
            assertThat(evidence.get("step")).isIn("hold_first","hold_second","bind_first","bind_second","register");
        }
        port.speak(stale);
        for(int i=0; i<10; i++) port.speak(System.nanoTime());
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(received.get(survivor.id())).isEqualTo(10));
        assertThat(ports.get(other.id()).offered).isZero();
        var next = create("c");
        var pair = command("bridge", survivor, next, null);
        assertThat(pair.state()).isEqualTo("done");
        assertThat(command("unbridge", survivor, next, pair.ref()).state()).isEqualTo("done");
        assertThat(sessions.close(next.id())).isTrue();
        assertThat(sessions.close(survivor.id())).isTrue();
        assertThat(sessions.availableMediaSlots()).isEqualTo(4);
    }

    @Test void onlyAnIdenticalRestRetryCanReuseACallId() {
        var first = sessions.create(request("single"));
        assertThat(sessions.create(new SessionCreateCommand(null, " single ", "127.0.0.1:43000",
                Codec.PCMU, 16000, "v=0\r\n"))).isSameAs(first);
        for (var retry : List.of(
                new SessionCreateCommand("other", "single", "127.0.0.1:43000", Codec.PCMU, 16000, "v=0\r\n"),
                new SessionCreateCommand(null, "single", "127.0.0.1:43002", Codec.PCMU, 16000, "v=0\r\n"),
                new SessionCreateCommand(null, "single", "127.0.0.1:43000", Codec.PCMA, 16000, "v=0\r\n"),
                new SessionCreateCommand(null, "single", "127.0.0.1:43000", Codec.PCMU, 8000, "v=0\r\n"),
                new SessionCreateCommand(null, "single", "127.0.0.1:43000", Codec.PCMU, 16000, "different"))) {
            assertThatThrownBy(() -> sessions.create(retry)).isInstanceOf(SessionConflictException.class)
                    .hasMessage("session_parameters_conflict");
        }
        assertThatThrownBy(() -> sessions.create(new SessionCreateCommand(null, "single", "127.0.0.1:43000",
                Codec.PCMU, 12000, "v=0\r\n"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(sessions.list(null)).hasSize(1);
        assertThat(sessions.close(first.id())).isTrue();
        assertThat(sessions.create(request("single"))).isNotSameAs(first);
    }

    @Test void manualCreateCannotAttachToASipReservationWhileOpening() throws Exception {
        var pending = sessions.beginSipSession(request("building"));
        assertThat(opening.await(2, TimeUnit.SECONDS)).isTrue();
        try {
            assertThatThrownBy(() -> sessions.create(request("building"))).isInstanceOf(SessionConflictException.class);
        } finally { allowOpen.countDown(); }
        assertThat(pending.completion().toCompletableFuture().get(3, TimeUnit.SECONDS).id()).isEqualTo("building");
    }

    @Test void tryingToBridgeAnExistingPairDoesNotUndoTheOldPair() {
        var a = create("a");
        var b = create("b");
        var c = create("c");
        var first = command("bridge", a, b, null);
        assertThat(command("bridge", c, b, null).state()).isEqualTo("rejected");
        assertThat(c.controls().mode()).isEqualTo("active");
        assertThat(a.bridgeId()).isNotEmpty().isEqualTo(first.ref()).isEqualTo(b.bridgeId());
        assertThat(command("unbridge", a, b, first.ref()).state()).isEqualTo("done");
    }

    @Test void probeFailureKeepsItsReservationButCannotSkipClosingAnOrdinaryCall() {
        var offer = new WebRtcOffer("0", "", CodecProfile.of(Codec.PCMU, 0, ""), null, 8000, "", "", "127.0.0.1");
        var leg = sessions.openAudioProbe(offer);
        probe.failure = new IllegalStateException("probe close");
        var ordinary = create("normal");
        assertThatThrownBy(leg::close).isSameAs(probe.failure);
        assertThatThrownBy(sessions::stop).isSameAs(probe.failure);
        sessions.stop();
        assertThat(ordinary.isActive()).isFalse();
        assertThat(ports.get("normal").closes.get()).isEqualTo(1);
        assertThat(probe.closes.get()).isEqualTo(1);
        assertThat(sessions.availableMediaSlots()).isEqualTo(3);
        assertThat(sessions.isRunning()).isFalse();
    }

    @Test void failedProbeDuringStopCancelsQueuedAndRunningSetups() throws Exception {
        sessions.openAudioProbe(new WebRtcOffer("0", "", CodecProfile.of(Codec.PCMU, 0, ""),
                null, 8000, "", "", "127.0.0.1"));
        probe.failure = new IllegalStateException("probe");
        var active = create("ordinary");
        var building = sessions.beginSipSession(request("building"));
        assertThat(opening.await(2, TimeUnit.SECONDS)).isTrue();
        var queued = sessions.beginSipSession(request("queued"));
        var stop = CompletableFuture.supplyAsync(() -> catchThrowable(sessions::stop));
        try {
            for (var task : List.of(building, queued)) {
                assertThatThrownBy(() -> task.completion().toCompletableFuture().get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(SessionSetupException.class);
            }
        } finally { allowOpen.countDown(); }
        assertThat(stop.get(5, TimeUnit.SECONDS)).isSameAs(probe.failure);
        assertThat(active.isActive()).isFalse();
        assertThat(ports.containsKey("queued")).isFalse();
        assertThat(ports.get("building").closes.get()).isEqualTo(1);
        assertThat(sessions.availableMediaSlots()).isEqualTo(3);
        assertThat(registry.get("speech.gateway.probe.quarantined").gauge().value()).isOne();
        assertThat(registry.get("speech.gateway.probe.cleanup.failed").counter().count()).isOne();
    }

    @Test void mediaFailureStillReservesOnePortAndPropagatesToOtherClosers() {
        var session = create("quarantine");
        var port = ports.get("quarantine");
        port.failure = new IllegalStateException("close");
        assertThatThrownBy(() -> sessions.close("quarantine")).hasCause(port.failure);
        assertThatThrownBy(session::close).isSameAs(port.failure);
        assertThat(port.closes.get()).isOne();
        assertThat(trace.trace(session.trace().rootId()).events()).extracting(TraceHub.Event::state)
                .contains("media_quarantined").doesNotContain("media_released");
        assertThat(sessions.availableMediaSlots()).isEqualTo(3);
    }

    @ParameterizedTest @ValueSource(strings={"off", "enabled", "damaged"})
    void optionalStorageCannotChangeUplinkInterruptOrderOrCleanup(String state, @TempDir Path dir) throws Exception {
        Path archive = dir.resolve("signals.json");
        if (state.equals("damaged")) java.nio.file.Files.writeString(archive, "broken");
        var store = new TraceHub(state.equals("off") ? "" : dir.toString(), new ObjectMapper());
        try {
            var session = sessions.create(request("capture"));
            session.observe(store.attach("capture", null, "udp", "capture"), true);
            session.onSipAnswered(false);
            var port = ports.get("capture");
            port.speak(System.nanoTime());
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(received.get("capture")).isOne());
            long old = System.nanoTime();
            assertThat(session.interrupt(0, "test")).isEqualTo(2);
            port.speak(old);
            port.speak(System.nanoTime());
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(received.get("capture")).isEqualTo(2));
            assertThat(sessions.close("capture")).isTrue();
            assertThat(port.closes.get()).isOne();
            assertThat(sessions.availableMediaSlots()).isEqualTo(4);
        } finally { store.close(); }
        if (state.equals("damaged")) assertThat(java.nio.file.Files.readString(archive)).isEqualTo("broken");
        if (state.equals("off")) assertThat(archive).doesNotExist();
    }

    @Test void brokenOptionalCountersDoNotBlockOrOccupyThePort() throws Exception {
        var port = new ControlledMediaPort() {
            @Override public Map<String, Long> audioMetrics() { throw new IllegalStateException("metrics"); }
            @Override public long receivedRtpPackets() { throw new IllegalStateException("rtp"); }
        };
        ports.put("stats", port);
        var session = create("stats");
        assertThat(sessions.close("stats")).isTrue();
        assertThat(trace.trace(session.trace().rootId()).events()).extracting(TraceHub.Event::state)
                .contains("media_released").doesNotContain("media_quarantined");
        var repeat = new FutureTask<Void>(() -> { session.close(); return null; });
        Thread.ofPlatform().daemon().start(repeat);
        repeat.get(2, TimeUnit.SECONDS);
        assertThat(port.closes.get()).isEqualTo(1);
        assertThat(sessions.availableMediaSlots()).isEqualTo(4);
    }
}
