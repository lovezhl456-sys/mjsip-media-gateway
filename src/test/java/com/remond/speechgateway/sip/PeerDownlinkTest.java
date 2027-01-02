package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class PeerDownlinkTest {
    private byte[] packet(PeerDownlink leg,int seq,boolean local) {
        var data=ByteBuffer.allocate(172);
        data.putShort((short)0x8000).putShort((short)seq).putInt(seq*160).putInt(3).rewind();
        return leg.decode(data,172,47600,local,local);
    }

    @Test void restoredPromotionUsesLaterOfBothCopiesEvenAtWrap() throws Exception {
        var mark=ByteBuffer.allocate(PeerBinding.BIDIRECTIONAL_CLOCK);
        var primary=new PeerDownlink();
        var spare=new PeerDownlink();
        primary.checkpoint(mark,false);
        assertEquals(320,packet(primary,65535,false).length);
        assertEquals(320,packet(spare,65535,true).length);
        assertEquals(320,packet(spare,0,true).length);
        var promoted=new PeerDownlink();
        promoted.checkpoint(mark,true);
        promoted.merge(spare);
        assertEquals(1,mark.getInt(8));
        assertNull(packet(promoted,65535,false));
        assertNull(packet(promoted,0,false));
        assertEquals(320,packet(promoted,1,false).length);
        promoted.merge(spare);
        assertNull(packet(promoted,1,true));
        assertEquals(320,packet(promoted,2,true).length);
    }

    @Test void malformedInputCannotAdvanceTheClock() throws Exception {
        var mark=ByteBuffer.allocate(PeerBinding.BIDIRECTIONAL_CLOCK);
        var receiver=new PeerDownlink();
        mark.putInt(8,65537);
        assertThrows(IOException.class,()->receiver.checkpoint(mark,true));
        assertNull(receiver.decode(ByteBuffer.allocate(10),10,47600,true,true));
        assertFalse(receiver.primed());
        assertEquals(320,packet(receiver,100,true).length);
        assertNull(packet(receiver,99,true));
    }
}
