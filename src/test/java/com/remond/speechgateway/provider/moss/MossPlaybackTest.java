package com.remond.speechgateway.provider.moss;

import static com.remond.speechgateway.provider.moss.MossPlayback.Receipt.chunk;
import static com.remond.speechgateway.provider.moss.MossPlayback.Receipt.complete;
import static com.remond.speechgateway.provider.moss.MossPlayback.Receipt.stopped;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MossPlaybackTest {
    private final MossPlayback.Reply old = new MossPlayback.Reply("old", "1");
    private final MossPlayback.Reply next = new MossPlayback.Reply("next", "2");
    private final AudioOutput output = new AudioOutput();
    private final List<MossPlayback.Receipt> receipts = new ArrayList<>();
    private final MossPlayback player = new MossPlayback(output, receipts::add, new SimpleMeterRegistry(), false);

    @Test
    void countsOnlyConfirmedSamplesAcrossChunksAndStop() {
        audio(old, "a", 960);
        audio(old, "b", 1280);
        assertEquals(3, output.callbacks.size());
        assertEquals(List.of(), receipts);

        output.callbacks.get(0).run();
        output.callbacks.get(1).run();
        player.stop(old, false, System.nanoTime());
        assertEquals(List.of(chunk(old, "a")), receipts);
        assertEquals(2, player.generation());
        player.pump(afterMillis(25));
        assertEquals(List.of(chunk(old, "a"), stopped(old, 10)), receipts);
        player.stop(old, false, System.nanoTime());
        player.interrupted(old, System.nanoTime());
        output.callbacks.get(2).run();
        player.pump(System.nanoTime());
        assertEquals(List.of(chunk(old, "a"), stopped(old, 10)), receipts);
    }

    @Test
    void waitsForRtpAfterAudioDoneAndFlushesOnlyTheOldRun() {
        audio(old, "a", 640);
        audio(next, "b", 672);
        player.done(next, System.nanoTime());
        assertEquals(1, output.callbacks.size());

        player.stop(old, false, System.nanoTime());
        player.pump(afterMillis(25));
        assertEquals(List.of(stopped(old, 0)), receipts);
        assertEquals(List.of(1L, 2L, 2L), output.generations);

        audio(old, "late", 640);
        player.interrupted(old, System.nanoTime());
        output.callbacks.get(1).run();
        player.pump(System.nanoTime());
        assertEquals(List.of(stopped(old, 0)), receipts);
        output.callbacks.get(2).run();
        player.pump(System.nanoTime());
        assertEquals(List.of(stopped(old, 0), chunk(next, "b"), complete(next)), receipts);
    }

    @Test
    void missingEarlierRtpCallbackCannotAcknowledgeLaterAudio() {
        audio(old, "a", 640);
        audio(old, "b", 640);
        player.done(old, System.nanoTime());
        output.callbacks.get(1).run();
        var failure = assertThrows(MossPlayback.Failure.class, () -> player.pump(afterMillis(1001)));
        assertEquals("moss_playback_stalled", failure.getMessage());
        assertEquals(List.of(), receipts);
    }

    @Test
    void stopBetweenContextAndBinaryStillConsumesTheOldMessage() {
        player.context(old, "a");
        player.stop(old, false, System.nanoTime());
        player.audio(new byte[640], System.nanoTime());
        audio(next, "b", 640);
        assertEquals(List.of(stopped(old, 0)), receipts);
        assertEquals(List.of(1L), output.generations);
    }

    @Test
    void interruptedWithoutIdsDoesNotStopNewRunWhenOldStopAwaitsTerminal() {
        audio(old, "a", 640);
        player.stop(old, false, System.nanoTime());
        player.pump(afterMillis(25));
        audio(next, "b", 640);
        player.interrupted(null, System.nanoTime());
        assertEquals(2, player.generation());
        assertEquals(List.of(stopped(old, 0)), receipts);
    }

    private void audio(MossPlayback.Reply reply, String chunk, int bytes) {
        player.context(reply, chunk);
        player.audio(new byte[bytes], System.nanoTime());
    }

    private static long afterMillis(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private static final class AudioOutput implements SpeechBackend.Output {
        final List<Runnable> callbacks = new ArrayList<>();
        final List<Long> generations = new ArrayList<>();
        long generation = 1;

        @Override public void play(long generation, byte[] pcm, int sampleRate) {}
        @Override public void transcript(long generation, String text) {}
        @Override public long interrupt(String reason) { return ++generation; }

        @Override
        public boolean offerModelAudio(long generation, byte[] pcm, int sampleRate, Runnable transmitted) {
            assertEquals(640, pcm.length);
            assertEquals(16000, sampleRate);
            generations.add(generation);
            callbacks.add(transmitted);
            return true;
        }
    }
}
