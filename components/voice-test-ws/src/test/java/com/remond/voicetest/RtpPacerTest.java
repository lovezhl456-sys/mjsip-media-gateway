package com.remond.voicetest;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RtpPacerTest {
    private static final long MS = 1_000_000L;

    @Test void smallDelaysDoNotShiftTheFollowingSentence() {
        var clock = new RtpPacer(0);
        for (int i = 0; i < 600; i++) {
            long expected = i * 20L * MS;
            long now = expected + switch (i % 6) {
                case 1 -> 25 * MS;
                case 2 -> 15 * MS;
                case 3 -> 5 * MS;
                default -> 0L;
            };
            assertEquals(0, Math.max(0, clock.waitNanos(now)));
            assertEquals(0, clock.advance(now));
            clock.sent(now);
            if (i % 6 == 5) assertEquals(20 * MS, clock.waitNanos(now));
        }
    }

    @Test void delayedWriteCannotBeFollowedByABurst() {
        var clock = new RtpPacer(0);
        assertEquals(0, clock.advance(0));
        clock.sent(29 * MS);
        assertEquals(10 * MS, clock.waitNanos(29 * MS));
        assertEquals(0, clock.advance(39 * MS));
        clock.sent(39 * MS);
        assertEquals(10 * MS, clock.waitNanos(39 * MS));
        assertEquals(0, clock.advance(49 * MS));
        clock.sent(49 * MS);
        assertEquals(11 * MS, clock.waitNanos(49 * MS));
    }

    @Test void longPauseAdvancesTimestampAndRetainsMinimumSpacingAcrossWrap() {
        long base = Long.MAX_VALUE - 2 * MS;
        var clock = new RtpPacer(base);
        assertEquals(0, clock.advance(base));
        clock.sent(base);
        assertEquals(20 * MS, clock.waitNanos(base));
        long late = base + 115 * MS;
        assertEquals(4, clock.advance(late));
        clock.sent(late);
        assertEquals(10 * MS, clock.waitNanos(late));
        assertEquals(0, clock.advance(late + 10 * MS));
        clock.sent(late + 10 * MS);
        assertEquals(15 * MS, clock.waitNanos(late + 10 * MS));
    }
}
