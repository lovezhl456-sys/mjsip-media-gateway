package com.remond.speechgateway.sip;

import com.remond.speechgateway.media.local.LocalDownlink;
import com.remond.speechgateway.provider.SpeechBackend;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StandbyAudioTest {
    private LocalDownlink.Receiver stream(int seq) {
        var reader=mock(LocalDownlink.Receiver.class);
        when(reader.isOpen()).thenReturn(true);
        when(reader.read(any())).thenAnswer(inv -> {
            ByteBuffer data=inv.getArgument(0);
            data.putShort((short)0x8000).putShort((short)seq).putInt(seq*160).putInt(3).put(new byte[160]);
            return 172;
        }).thenReturn(0);
        return reader;
    }

    @Test void delayedBindReopensOnceWithoutPlayingTheSamePacketOrStealingThePromotedLink() {
        var calls=new AtomicInteger();
        var out=mock(SpeechBackend.Output.class);
        var old=stream(9);
        var restored=stream(9);
        long gap=StandbyAudio.RETRY_NANOS;
        var warm=new StandbyAudio(47600,()->switch(calls.incrementAndGet()) {
            case 1 -> null;
            case 2 -> old;
            default -> restored;
        },out,new AtomicLong(4));
        warm.pump(0);
        warm.pump(gap-1);
        assertEquals(1,calls.get());
        warm.pump(gap);
        when(old.isOpen()).thenReturn(false);
        warm.pump(gap+10);
        warm.pump(gap*2);
        var clock=new PeerDownlink();
        assertSame(restored,warm.transfer(clock));
        assertTrue(clock.primed());
        warm.pump(gap*3);
        warm.close();
        assertEquals(3,calls.get());
        verify(out,times(1)).play(eq(4L),any(byte[].class),eq(8000));
        verify(restored,never()).close();
    }

    @Test void takeoverDuringReconnectionStillKeepsLastSequence() {
        var reader=stream(10);
        var warm=new StandbyAudio(47600,()->reader,mock(SpeechBackend.Output.class),new AtomicLong(1));
        warm.pump(0);
        when(reader.isOpen()).thenReturn(false);
        var next=new PeerDownlink();
        assertNull(warm.transfer(next));
        assertTrue(next.primed());
    }
}
