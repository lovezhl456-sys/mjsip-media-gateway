package com.remond.speechgateway.media.local;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.jitter.FixedJitterBuffer;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.format.AVProfile;

class G711OverflowTest {
    private final FixedJitterBuffer buffer = new FixedJitterBuffer(new RtpClock(new WallClock()), 50);
    private final List<Integer> overflow = new ArrayList<>();

    private void offer(int seq, int codec, int code) {
        byte[] payload = new byte[160];
        Arrays.fill(payload, (byte)code);
        var packet = new RtpPacket(false);
        packet.wrap(false, codec, seq, (0xfffffe00L + seq * 160L) & 0xffffffffL, 7, payload, 0, payload.length);
        buffer.write(packet, AVProfile.audio.find(codec));
    }

    private List<Integer> drain() {
        var result = new ArrayList<Integer>();
        while (true) {
            var frame = buffer.read(0);
            if (frame == null) return result;
            try {
                result.add((int)frame.getSequenceNumber());
                assertTrue(frame.getDuration() > 0);
            } finally {
                frame.recycle();
            }
        }
    }

    @ParameterizedTest @ValueSource(ints={0,8})
    void keepsShortSpeechAcrossTimestampWrapAndStillBoundsBacklog(int codec) {
        buffer.setG711Overflow(overflow::add);
        int zero = codec == 0 ? 0xff : 0xd5;
        for (int i=0; i<24; i++) offer(i,codec,i<8 ? 0x24 : zero ^ ((i%2)*128));
        assertEquals(List.of(0,1,2,3,4,5,6,7,8,23),drain());
        assertEquals(14,overflow.size());
        assertTrue(overflow.stream().allMatch(i->i==9));
        assertEquals(14,buffer.getDropped());
    }

    @Test void disabledAndRestartedBufferKeepOriginalEviction() {
        for (int pass=0; pass<2; pass++) {
            for (int i=0; i<12; i++) offer(i,0,i<8 ? 0x44 : 0xff);
            assertEquals(List.of(2,3,4,5,6,7,8,9,10,11),drain());
            buffer.setG711Overflow(overflow::add);
            buffer.restart();
        }
        assertTrue(overflow.isEmpty());
    }

    @Test void aQuietSampleAndAnIsolatedSilenceAreRetainedAsAudio() {
        buffer.setG711Overflow(overflow::add);
        for (int i=0; i<11; i++) offer(i,0, i==6 ? 0xff : i>3 ? 0xfe : 0x14);
        assertEquals(List.of(1,2,3,4,5,6,7,8,9,10),drain());
        assertEquals(List.of(0),overflow);
    }

    @Test void noUnlimitedAgeWhenOverloadContinues() {
        buffer.setG711Overflow(overflow::add);
        for (int i=0; i<64; i++) offer(i,0,i<8 ? 0x24 : 0xff);
        assertEquals(List.of(54,55,56,57,58,59,60,61,62,63),drain());
        assertEquals(54,overflow.size());
    }

    @Test void interruptCutsBufferedSpeechBeforeReadOrFirstReplacementWrite() {
        buffer.setG711Overflow(overflow::add);
        for (int i=0; i<9; i++) offer(i,0,0x22);
        buffer.discardQueuedG711();
        assertNull(buffer.read(0));
        for (int i=9; i<16; i++) offer(i,0,0x22);
        buffer.discardQueuedG711();
        for (int i=16; i<20; i++) offer(i,0,0x55);
        assertEquals(List.of(16,17,18,19),drain());
    }
}
