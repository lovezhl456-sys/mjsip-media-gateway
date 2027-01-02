package com.remond.speechgateway.media.engine;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpPacket;

class G711FramerTest {
    private RtpPacket packet(int pt,int seq,int offset,int count) {
        byte[] data=signal(offset,count);
        var packet=new RtpPacket(false);
        packet.wrap(false,pt,(seq+65533)&65535,(0xfffffee5L+offset)&0xffffffffL,33,data,0,count);
        return packet;
    }

    private byte[] signal(int offset,int count) {
        byte[] data=new byte[count];
        for(int i=0;i<count;i++) data[i]=(byte)((i+offset)*37);
        return data;
    }

    @Test void fourDurationsBothLawsAndRtpWrapKeepEverySampleExactlyOnce() {
        for(int pt:new int[]{0,8}) for(int length:new int[]{80,160,240,320}) {
            var engine=PacketEngine.narrow(pt,20,false);
            int total=960;
            for(int i=0;i<total/length;i++) engine.enqueue(packet(pt,i,i*length,length));
            for(int i=0;i<total/160;i++) {
                var frame=engine.read();
                assertNotNull(frame);
                assertEquals(AudioOrigin.ORIGINAL,((AudioContext)frame.getAudioContext()).origin());
                assertArrayEquals(G711.decode(signal(i*160,160),pt),Arrays.copyOf(frame.getData(),320));
                frame.recycle();
            }
            assertEquals(total/length,engine.metrics().get("arrived"));
            assertEquals(6,engine.metrics().get("decoded"));
            assertEquals(0,engine.metrics().get("plcMs"));
            assertEquals(length/8,engine.metrics().get("rxPacketMs"));
            engine.close();
        }
    }

    @Test void outOfOrderDuplicateAndMixedDurationsUseRtpTimestampInsteadOfPacketIndex() {
        var engine=PacketEngine.narrow(0,20,false);
        engine.enqueue(packet(0,0,0,240));
        engine.enqueue(packet(0,2,320,160));
        engine.enqueue(packet(0,1,240,80));
        assertFalse(engine.enqueue(packet(0,1,240,80)));
        engine.enqueue(packet(0,3,480,320));
        for(int i=0;i<5;i++) {
            var frame=engine.read();
            assertArrayEquals(G711.decode(signal(i*160,160),0),Arrays.copyOf(frame.getData(),320));
            frame.recycle();
        }
        assertEquals(1,engine.metrics().get("duplicate"));
        assertEquals(1,engine.metrics().get("packets40Ms"));
    }

    @Test void lostHalfNeverDisplacesTheNextTenMillisecondsOrCountsAsFreshOnset() {
        var engine=PacketEngine.narrow(8,20,false);
        for(int i=0;i<6;i++) if(i!=2) engine.enqueue(packet(8,i,80*i,80));
        engine.read().recycle();
        var half=engine.read();
        assertEquals(AudioOrigin.PLC,((AudioContext)half.getAudioContext()).origin());
        assertArrayEquals(G711.decode(signal(240,80),8),Arrays.copyOfRange(half.getData(),160,320));
        half.recycle();
        assertFalse(engine.enqueue(packet(8,2,160,80)));
        assertEquals(10,engine.metrics().get("partialLossMs"));
        assertEquals(10,engine.metrics().get("plcMs"));
        var next=engine.read();
        assertEquals(AudioOrigin.ORIGINAL,((AudioContext)next.getAudioContext()).origin());
        next.recycle();
    }

    @Test void staleHalfFromFormerGridCannotCorruptAValidFrame() {
        var engine=PacketEngine.narrow(0,20,false);
        engine.enqueue(packet(0,0,0,80));
        engine.enqueue(packet(0,1,80,80));
        engine.enqueue(packet(0,2,160,80));
        assertFalse(engine.enqueue(packet(0,3,147,80)));
        assertEquals(1,engine.metrics().get("invalid"));
        engine.enqueue(packet(0,4,240,80));
        for(int i=0;i<2;i++) {
            var frame=engine.read();
            assertArrayEquals(G711.decode(signal(i*160,160),0),Arrays.copyOf(frame.getData(),320));
            frame.recycle();
        }
    }

    @Test void aSingleLargePacketIsNotAStableQueueAndOddWidthsAreRejected() {
        var engine=PacketEngine.narrow(0,20);
        assertFalse(engine.enqueue(packet(0,0,0,320)));
        assertNull(engine.read());
        for(int width:new int[]{79,161,319,400}) assertFalse(engine.enqueue(packet(0,1,320,width)));
        assertEquals(4,engine.metrics().get("invalid"));
    }
}
