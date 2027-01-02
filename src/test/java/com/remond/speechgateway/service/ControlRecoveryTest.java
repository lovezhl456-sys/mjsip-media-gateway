package com.remond.speechgateway.service;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.operations.CallDesk;
import com.remond.speechgateway.provider.SpeechBackend;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class ControlRecoveryTest {
    @TempDir Path root;

    private static class Fault implements SpeechBackend {
        String stage;
        long input;
        int accepts;
        boolean persistent;
        final AtomicInteger attempts = new AtomicInteger();

        Fault(String stage) { this.stage = stage; }
        private void fault(String point) {
            if (point.equals(stage) && (attempts.incrementAndGet() == 1 || persistent))
                throw new IllegalStateException("internal sample failure");
        }
        @Override public void accept(long gen, PcmPacket packet) { input = gen; accepts++; }
        @Override public void interrupt(long generation) { fault("advance"); }
        @Override public void controlSuspended() { fault("suspend"); }
        @Override public void resumedAfterHold() { fault("resume"); }
        @Override public void close() {}
        @Override public long interruptExternally(LongSupplier advance) {
            fault("before");
            if (stage.equals("missing")) { stage = ""; return 0; }
            long generation = advance.getAsLong();
            if (stage.equals("twice")) { stage = ""; advance.getAsLong(); }
            fault("after");
            return generation;
        }
    }

    @ParameterizedTest @ValueSource(strings = {"suspend", "resume", "advance", "after", "before", "missing", "twice"})
    void retriesDoNotRepeatFailedEffectsOrReplaceARecoveredRoute(String stage) throws Exception {
        try (var calls = new ControlCalls(root)) {
            var plugin = new Fault(stage);
            var s = calls.open("caller", plugin);
            long stale = System.nanoTime();
            boolean stop = stage.equals("resume");
            if (stop) assertThat(calls.desk.execute(calls.command(s, "play")).state()).isEqualTo("queued");
            var command = calls.command(s, stop ? "stop" : "play");
            long before = s.generation();
            var failed = calls.desk.execute(command);
            assertThat(failed.state()).isEqualTo("failed");
            int attempts = plugin.attempts.get();
            assertThat(calls.desk.execute(command)).isEqualTo(failed);
            assertThat(plugin.attempts).hasValue(attempts);
            assertThat(s.controls().mode()).isEqualTo("active");
            assertThat(s.controls().playId()).isEmpty();
            assertThat(s.controls().waiting()).isZero();
            if (!stage.equals("before") && !stage.equals("missing")) {
                assertThat(s.generation()).isGreaterThan(before);
                calls.ports.get(s.id()).speak(stale);
                assertThat(plugin.accepts).isZero();
            }
            calls.ports.get(s.id()).speak(System.nanoTime());
            assertThat(plugin.input).isEqualTo(s.generation());
            assertThat(plugin.accepts).isEqualTo(1);
            var errors = calls.trace.trace(s.trace().rootId()).events().stream()
                    .filter(e -> e.ref().equals(command.commandId())).toList();
            assertThat(errors).hasSize(1);
            assertThat(errors.getFirst().fields()).containsKeys("step", "recovery", "before", "generation");
            assertThat(calls.desk.execute(calls.command(s, "play")).state()).isEqualTo("queued");
            assertThat(calls.desk.execute(calls.command(s, "stop")).state()).isEqualTo("done");
        }
    }

    @Test void permanentResumeFailureEndsCallInsteadOfReportingTransfer() throws Exception {
        try (var calls = new ControlCalls(root)) {
            var plugin = new Fault("resume");
            plugin.persistent = true;
            var s = calls.open("permanent", plugin);
            assertThat(calls.desk.execute(calls.command(s, "hold")).state()).isEqualTo("done");
            var cmd = calls.command(s, "resumeCall");
            var result = calls.desk.execute(cmd);
            assertThat(result.state()).isEqualTo("failed");
            assertThat(s.controls().mode()).isEqualTo("ending");
            assertThat(s.hangupRequested()).isTrue();
            assertThat(calls.desk.execute(cmd)).isEqualTo(result);
            assertThat(plugin.attempts).hasValue(2);
            assertThat(calls.desk.lines()).isEmpty();
            assertThat(calls.sessions.close(s.id())).isTrue();
            assertThat(calls.ports.get(s.id()).closes).hasValue(1);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"pausePlayback", "replace", "hold", "setMute"})
    void failedMediaCutCannotKeepOldPromptOrLeakMutedOutput(String action) throws Exception {
        try (var calls = new ControlCalls(root)) {
            var plugin = new Fault("");
            var s = calls.open("playing", plugin);
            if (!action.equals("setMute")) {
                var play = calls.command(s, "play");
                assertThat(calls.desk.execute(play).state()).isEqualTo("queued");
                s.play(s.controls().revision(), s.generation(), "waiting", "test", new byte[320],
                        GatewaySession.PlayMode.ENQUEUE);
            }
            plugin.stage = "advance";
            var command = calls.command(s, action);
            if (action.equals("replace")) command = new CallDesk.Command(command.commandId(), "play",
                    command.target(), command.expiresAt(), "test", "replace", null, "output", null, null,
                    null, null, null);
            assertThat(calls.desk.execute(command).state()).isEqualTo("failed");
            assertThat(s.controls().mode()).isEqualTo("active");
            assertThat(s.controls().muteOutput()).isFalse();
            assertThat(s.controls().playId()).isEmpty();
            assertThat(s.controls().waiting()).isZero();
        }
    }

    @Test void automaticEndRecoversOnceWithoutClosingRecoveredSession() throws Exception {
        try (var calls = new ControlCalls(root)) {
            var plugin = new Fault("resume");
            calls.ports.put("pump", new ControlledMediaPort() {
                @Override public boolean offerPcm(long gen, byte[] pcm, Runnable sent) { sent.run(); return true; }
            });
            var s = calls.open("pump", plugin);
            var play = calls.command(s, "play");
            assertThat(calls.desk.execute(play).state()).isEqualTo("queued");
            s.play(s.controls().revision(), s.generation(), "tiny", "test", new byte[320],
                    GatewaySession.PlayMode.REPLACE);
            await().untilAsserted(() -> {
                assertThat(plugin.attempts).hasValue(2);
                assertThat(s.controls().mode()).isEqualTo("active");
                assertThat(calls.sessions.find(s.id())).contains(s);
            });
        }
    }
}
