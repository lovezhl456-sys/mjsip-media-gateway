package com.remond.speechgateway.sip.relay;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class RelayCallTest {
    private final RelayWire.Hello first=new RelayWire.Hello("probe-"+"a".repeat(32),"b".repeat(32),'p');
    private final RelayWire.Hello second=new RelayWire.Hello(first.id(),first.pair(),'s');
    private final RelayWire.Hello retry=new RelayWire.Hello(first.id(),first.pair(),'r');
    private final SpeechBackend backend=mock(SpeechBackend.class);
    private final RelayWire a=mock(RelayWire.class),b=mock(RelayWire.class);
    private final RelayCall call=new RelayCall(first,(key,out)->backend);

    private RelayWire.Packet pcm(long time) {
        return new RelayWire.Packet(RelayWire.PCM,1,new byte[320],time);
    }

    @Test void oneInputTwoDownlinksWithFailoverAndNoAutomaticTakeback() throws Exception {
        var x=call.join(0,first,a,0);
        var y=call.join(1,second,b,0);
        call.ready(x,0);call.ready(y,0);
        assertTrue(call.input(x,pcm(55)));
        assertFalse(call.input(y,pcm(100)));
        verify(backend,times(1)).accept(eq(1L),any(PcmPacket.class));
        byte[] media=new byte[320];
        call.play(1,media,8000);
        verify(a).offer(RelayWire.PCM,1,media);
        verify(b).offer(RelayWire.PCM,1,media);
        long deadline=RelayCall.STALE+55;
        assertFalse(call.input(y,pcm(deadline-1)));
        assertTrue(call.input(y,pcm(deadline)));
        verify(backend).interrupt(2L);
        assertFalse(call.input(x,pcm(deadline+10)));
        call.leave(x,deadline+15,false);
        var z=call.join(0,retry,a,deadline+20);
        call.ready(z,deadline+24);
        assertFalse(call.input(z,pcm(deadline+30)));
        assertFalse(call.input(x,pcm(deadline+700_000_000L)));
        verify(backend,times(1)).accept(eq(2L),any(PcmPacket.class));
        call.play(1,media,8000);
        verify(a,times(1)).offer(RelayWire.PCM,1,media);
        call.leave(y,deadline+42,false);
        verify(backend).interrupt(3L);
        assertTrue(call.input(z,pcm(deadline+53)));
        call.close();
        call.close();
        verify(backend).close();
    }

    @Test void ticketNodeAndConnectionAreBoundBeforeAudio() throws Exception {
        assertThrows(IOException.class,()->call.join(0,retry,a,1));
        var x=call.join(0,first,a,2);
        assertFalse(call.input(x,pcm(3)));
        assertThrows(IOException.class,()->call.join(1,first,b,5));
        assertThrows(IOException.class,()->call.join(0,second,b,6));
        assertThrows(IOException.class,()->call.join(1,new RelayWire.Hello(first.id(),"c".repeat(32),'s'),b,5));
        assertThrows(IOException.class,()->call.join(1,retry,b,7));
        assertTrue(call.ready(x,12));
        assertTrue(call.input(x,new RelayWire.Packet(RelayWire.PCM,2,new byte[320],14)));
        assertFalse(call.input(x,pcm(15)));
        call.input(x,new RelayWire.Packet(RelayWire.DIGIT,2,new byte[]{'a'},16));
        verify(backend,never()).dtmf(anyString());
        call.input(x,new RelayWire.Packet(RelayWire.DIGIT,2,new byte[]{'5'},18));
        verify(backend).dtmf("5");
    }

    @Test void lostLastNodeHasAFiniteGraceButNormalHangupIsFinal() throws Exception {
        when(backend.status()).thenReturn(SpeechStatus.READY);
        var x=call.join(0,first,a,200);
        call.leave(x,210,false);
        assertFalse(call.expired(210+RelayCall.RECOVER-1));
        assertTrue(call.expired(210+RelayCall.RECOVER));
        var recovery=call.join(0,retry,a,230);
        call.leave(recovery,235,true);
        assertTrue(call.expired(235));
        call.close();
        assertThrows(IOException.class,()->call.join(1,second,b,236));
    }

    @Test void keepaliveNeitherHidesLostInputNorStealsAHealthyCall() throws Exception {
        var x=call.join(0,first,a,0);
        var y=call.join(1,second,b,0);
        call.ready(x,0);call.ready(y,0);
        assertTrue(call.input(x,pcm(10)));
        long due=10+RelayCall.STALE;
        assertFalse(call.input(x,new RelayWire.Packet(RelayWire.PULSE,1,new byte[0],due-1)));
        assertTrue(call.input(y,pcm(due)));
        assertFalse(call.input(x,new RelayWire.Packet(RelayWire.PULSE,1,new byte[0],due*3)));
        verify(backend,times(1)).interrupt(anyLong());
        assertTrue(call.input(y,pcm(due*3+1)));
        verify(backend,times(2)).accept(eq(2L),any(PcmPacket.class));
    }

    @Test void noAnonymousPairOrWildcardInterface() {
        assertThrows(IllegalArgumentException.class,()->new RelayWire.Hello(first.id(),first.pair(),'z'));
        assertThrows(IllegalArgumentException.class,()->new RelayWire.Hello("wrong",first.pair(),'s'));
        assertThrows(IllegalArgumentException.class,()->new RelayWire.Hello(first.id(),"bad",'r'));
        assertThrows(IOException.class,()->RelayTls.destination("0.0.0.0",19987));
        assertThrows(IOException.class,()->RelayTls.destination("127.0.0.1",80));
    }
}
