package com.remond.speechgateway.sip;

import static com.remond.speechgateway.media.rtp.RtpEndpoint.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

import com.remond.speechgateway.domain.Codec;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SipMediaRefreshTest {
    private static byte[] offer(String host,int port,String direction,int duration) {
        return ("v=0\r\no=- 3 4 IN IP4 127.0.0.1\r\ns=call\r\nc=IN IP4 "+host+
                "\r\nt=0 0\r\nm=audio "+port+" RTP/AVP 0 101\r\na=ptime:"+duration+
                "\r\na=rtpmap:101 telephone-event/8000\r\na="+direction+"\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private SipMediaRefresh create() throws Exception {
        var first=SdpOffer.media(offer("127.0.0.1",24000,"sendrecv",20),false);
        return new SipMediaRefresh(first, first.select(false), "127.0.0.1", 5060, 41, true);
    }

    private static byte[] mixed(String clocks) {
        String wire = "v=0\r\no=- 3 5 IN IP4 127.0.0.1\r\ns=call\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
                + "m=audio 24000 RTP/AVP 113 0 " + clocks + "\r\na=rtpmap:113 opus/48000/2\r\n"
                + (clocks.contains("101") ? "a=rtpmap:101 telephone-event/8000\r\n" : "")
                + (clocks.contains("107") ? "a=rtpmap:107 telephone-event/48000\r\n" : "")
                + "a=ptime:30\r\na=sendrecv\r\n";
        return wire.getBytes(StandardCharsets.US_ASCII);
    }

    @Test void refreshKeepsTheChosenClockWhenBothTelephoneEventRatesAreOffered() throws Exception {
        var body = mixed("101 107");
        var first = SdpOffer.media(body, true);
        var chosen = first.select(true);
        assertEquals(Codec.PCMU, chosen.codec());
        assertEquals(101, first.event(chosen));
        var refresh = new SipMediaRefresh(first, chosen, "127.0.0.1", 5060, 41, true);
        assertEquals(30, refresh.select(body).packetMs());
        assertEquals(30, refresh.select(mixed("107 101")).packetMs());
        assertThrows(SdpParseException.class, () -> refresh.select(mixed("107")));
        byte[] changed = new String(body, StandardCharsets.US_ASCII).replace("101", "103")
                .getBytes(StandardCharsets.US_ASCII);
        assertThrows(SdpParseException.class, () -> refresh.select(changed));
        assertEquals(30, refresh.select(mixed("101")).packetMs());
        assertThrows(SdpParseException.class, () -> create().select(body));
    }

    @Test void cseqAndOriginMustMatchTheInitialDialogSource() throws Exception {
        var state=create();
        assertFalse(state.acceptRequest("127.0.0.1",5080,42));
        assertFalse(state.acceptRequest("127.0.0.2",5060,42));
        assertFalse(state.acceptRequest("127.0.0.1",5060,41));
        assertTrue(state.acceptRequest("127.0.0.1",5060,42));
        assertFalse(state.acceptRequest("127.0.0.1",5060,42));
        assertThrows(SdpParseException.class,()->state.select(offer("127.0.0.2",24002,"sendrecv",30)));
        assertThrows(IllegalArgumentException.class,()->state.select(offer("127.0.0.1",65535,"sendrecv",30)));
        assertThrows(SdpParseException.class,()->SdpOffer.media(offer("127.0.0.1",24000,"inactive",20),true));
    }

    @Test void silenceAndHoldUseDifferentClocksAndRefreshCannotKeepAnOrphanForever() throws Exception {
        var state=create();
        var base="v=0\r\no=- 321 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 4822 RTP/AVP 0\r\na=sendrecv\r\n";
        var hold=state.select(offer("0.0.0.0",9,"sendrecv",10));
        assertEquals(HELD,hold.direction());
        assertEquals("127.0.0.1:24000",hold.peer());
        assertTrue(state.timedOut(40,10,20,100));
        state.applied(hold,50);
        assertTrue(state.answer(base).contains("o=- 321 2 IN IP4"));
        assertTrue(state.answer(base).endsWith("a=inactive\r\n"));
        assertFalse(state.timedOut(90,20,20,100));
        state.applied(hold,140);
        assertTrue(state.timedOut(150,150,20,100));
        assertEquals(RECEIVE,state.select(offer("127.0.0.1",24002,"sendonly",30)).direction());
        assertEquals(SEND,state.select(offer("127.0.0.1",24002,"recvonly",30)).direction());
        state.applied(state.select(offer("127.0.0.1",24002,"sendrecv",40)),160);
        assertTrue(state.answer(base).contains("o=- 321 3 IN IP4"));
        assertTrue(state.answer(base).endsWith("a=sendrecv\r\n"));
        assertFalse(state.timedOut(165,160,20,100));
    }
}
