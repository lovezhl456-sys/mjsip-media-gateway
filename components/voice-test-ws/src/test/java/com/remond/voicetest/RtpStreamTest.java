package com.remond.voicetest;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RtpStreamTest {
    @Test void clockWrapAndSamplingGaps() {
        for (int pt : new int[]{0,8}) {
            var tx = new RtpStream(pt, 65535, -160, 1);
            var rx = new RtpStream(pt);
            var payload = new byte[160];
            payload[1] = 69;
            for (int step : new int[]{1,1,4}) {
                var packet = tx.packet(payload,step);
                assertEquals(172, packet.length);
                assertArrayEquals(payload, rx.accept(ByteBuffer.wrap(packet)));
                assertThrows(IllegalArgumentException.class, () -> rx.accept(ByteBuffer.wrap(packet)));
            }
            assertEquals(3, rx.skipped());
        }
    }

    @Test void rejectsInvalidHeaderAndUnannouncedClockOrSsrcChange() {
        var rx = new RtpStream(0);
        var tx = new RtpStream(0,100,160,123);
        rx.accept(ByteBuffer.wrap(tx.packet(new byte[160],1)));
        byte[] valid = tx.packet(new byte[160],1);
        for (int offset : new int[]{0,1,7,11}) {
            byte[] bad = valid.clone();
            bad[offset] ^= 1;
            assertThrows(IllegalArgumentException.class, () -> rx.accept(ByteBuffer.wrap(bad)));
        }
        assertThrows(IllegalArgumentException.class, () -> rx.accept(ByteBuffer.allocate(160)));
        rx.accept(ByteBuffer.wrap(valid));
    }

    @Test void queuedOldVoiceNeverLeaksAcrossClearAndBlockedSendGetsNoSuccessReceipt() throws Exception {
        var began = new CountDownLatch(1);
        var next = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var called = new AtomicInteger();
        List<String> events = new CopyOnWriteArrayList<>();
        try (var writer = new VoiceWriter(new VoiceWriter.Sink() {
            public void text(String value) { events.add("clear"); }
            public void binary(byte[] packet) {
                if (packet[12] == 0) {
                    began.countDown();
                    try { unblock.await(2, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    events.add("old");
                } else if (packet[12] == 1) events.add("new");
            }
        })) {
            writer.offer(1,new byte[160],called::incrementAndGet);
            writer.offer(1,new byte[160],called::incrementAndGet);
            writer.start(0);
            assertTrue(began.await(2,TimeUnit.SECONDS));
            writer.advance(2);
            assertFalse(writer.offer(1,new byte[160],null));
            var voice = new byte[160];
            voice[0] = 1;
            writer.offer(2,voice,next::countDown);
            unblock.countDown();
            assertTrue(next.await(2,TimeUnit.SECONDS));
            writer.stopAudio();
            writer.callbacksStopped().toCompletableFuture().get(2,TimeUnit.SECONDS);
            assertEquals(List.of("old","clear","new"),events);
            assertEquals(0,called.get());
        } finally { unblock.countDown(); }
    }
}
