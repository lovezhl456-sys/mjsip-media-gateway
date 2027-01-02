package com.remond.speechgateway.media.signal;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class StreamingResamplerTest {
    @Test void arbitraryChunksDoNotMoveTheSamplingClockOrLeakAcrossCuts() {
        var random = new Random(1701);
        for (int from : new int[]{8000, 16000, 24000, 48000}) {
            byte[] input = new byte[from / 5];
            random.nextBytes(input);
            for (int to : new int[]{8000, 16000, 24000, 48000}) {
                var whole = new StreamingResampler().convert(input, from, to);
                assertEquals(to / 5, whole.length);
                var split = new StreamingResampler();
                var result = new ByteArrayOutputStream();
                for (int i = 0; i < input.length;) {
                    int next = Math.min(i + 2 * (1 + random.nextInt(147)), input.length);
                    result.writeBytes(split.convert(Arrays.copyOfRange(input, i, next), from, to));
                    i = next;
                }
                assertArrayEquals(whole, result.toByteArray());
                split.reset();
                assertArrayEquals(new byte[to / 25], split.convert(new byte[from / 25], from, to));
            }
        }
    }

    @Test void antialiasingKeepsTelephoneSpeechAndSuppressesFoldedTones() {
        for (int rate : new int[]{16000, 24000, 48000}) {
            assertTrue(gainDb(rate, 1000) > -.1);
            assertTrue(gainDb(rate, 3400) > -.8);
            assertTrue(gainDb(rate, 4100) < -30);
            assertTrue(gainDb(rate, 5000) < -55);
        }
    }

    private static double gainDb(int rate, int hz) {
        var in = ByteBuffer.allocate(rate / 25).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < rate / 50; i++)
            in.putShort((short) Math.round(12000 * Math.sin(Math.TAU * hz * i / rate)));
        var converter = new StreamingResampler();
        converter.convert(in.array(), rate, 8000);
        var out = ByteBuffer.wrap(converter.convert(in.array(), rate, 8000)).order(ByteOrder.LITTLE_ENDIAN);
        double power = 0;
        while (out.hasRemaining()) {
            double value = out.getShort();
            power += value * value;
        }
        return 10 * Math.log10(power / 80 / 12000 / 12000);
    }

    @Test void invalidInputDoesNotPoisonTheFollowingStream() {
        var stream = new StreamingResampler();
        assertThrows(IllegalArgumentException.class, () -> stream.convert(new byte[3], 16000, 8000));
        assertThrows(IllegalArgumentException.class, () -> stream.convert(new byte[2], 0, 8000));
        assertEquals(320, stream.convert(new byte[960], 24000, 8000).length);
    }
}
