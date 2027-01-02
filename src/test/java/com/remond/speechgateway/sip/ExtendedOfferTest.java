package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import com.remond.speechgateway.domain.Codec;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ExtendedOfferTest {
    private static byte[] offer(String formats,String attr) {
        return ("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"+
                "m=audio 32002 RTP/AVP "+formats+"\r\n"+attr+"a=ptime:20\r\na=sendrecv\r\n").getBytes(StandardCharsets.US_ASCII);
    }
    @Test void preferenceFallsBackToG711AndKeepsDynamicClockAndPt() throws Exception {
        var encoded=offer("113 8 9 18 0 111 101","a=rtpmap:113 opus/48000/2\r\n"+
                "a=fmtp:113 minptime=10;useinbandfec=1;maxaveragebitrate=18000;maxplaybackrate=12000\r\n"+
                "a=rtpmap:111 telephone-event/48000\r\na=rtpmap:101 telephone-event/8000\r\n");
        var sdp=SdpOffer.media(encoded,true);
        var wide=sdp.select(true);
        assertEquals(Codec.OPUS,wide.codec());
        assertEquals(113,wide.pt());
        assertEquals(18000,wide.bitrate());
        assertEquals(12000,wide.playbackRate());
        assertTrue(wide.fec());
        assertEquals(111,sdp.event(wide));
        assertEquals(48000,sdp.eventRate(wide));
        var old=sdp.select(false);
        assertEquals(Codec.PCMU,old.codec());
        assertEquals(101,sdp.event(old));
    }

    @Test void variableDurationsNeverKeepOpusAsARefreshOrPreferredOption() throws Exception {
        String opus = "a=rtpmap:113 opus/48000/2\r\na=rtpmap:101 telephone-event/8000\r\n";
        var original = new String(offer("113 0 101", opus), StandardCharsets.US_ASCII);
        for (int ms : new int[]{10, 30, 40}) {
            byte[] wire = original.replace("ptime:20", "ptime:" + ms).getBytes(StandardCharsets.US_ASCII);
            for (var result : java.util.List.of(SdpOffer.media(wire, true), SdpOffer.refresh(wire, true))) {
                assertEquals(Codec.PCMU, result.select(true).codec());
                assertNull(result.retained(Codec.OPUS));
                assertEquals(101, result.event(result.select(true)));
            }
            byte[] only = original.replace("113 0 101", "113 101").replace("ptime:20", "ptime:" + ms)
                    .getBytes(StandardCharsets.US_ASCII);
            assertThrows(SdpParseException.class, () -> SdpOffer.media(only, true));
        }
    }

    @Test void variableDurationsAreOnlyNegotiatedForIncomingG711() throws Exception {
        var src=new String(offer("9 8",""), StandardCharsets.US_ASCII);
        for(int ms:new int[]{10,30,40}) {
            var body=src.replace("ptime:20","ptime:"+ms).getBytes(StandardCharsets.US_ASCII);
            var selected=SdpOffer.media(body,true);
            assertEquals(ms,selected.ptimeMs());
            assertEquals(Codec.PCMA,selected.select(true).codec());
            assertThrows(SdpParseException.class,()->SdpOffer.parse(body));
            var command=SipUdpServer.mediaOffer("id",null,body,null,null,16000,false);
            assertTrue(command.remoteSdp().contains("a=ptime:"+ms+"\r\n"));
        }
        for(String value:new String[]{"15","60","10\r\na=maxptime:10","20\r\na=ptime:30"}) {
            byte[] body=src.replace("ptime:20","ptime:"+value).getBytes(StandardCharsets.US_ASCII);
            assertThrows(SdpParseException.class,()->SdpOffer.media(body,true));
        }
        var bad=src.replace("9 8","9").replace("ptime:20","ptime:40").getBytes(StandardCharsets.US_ASCII);
        assertThrows(SdpParseException.class,()->SdpOffer.media(bad,true));
    }

    @Test void answerBuilderUsesTheNegotiatedCodecClock() {
        var opus = new SdpAnswer("1", "127.0.0.1", 30002, SdpCodec.OPUS, 101).encode();
        assertTrue(opus.contains("a=rtpmap:111 opus/48000/2\r\n"));
        assertTrue(opus.contains("a=fmtp:111 useinbandfec=1"));
        assertTrue(opus.contains("telephone-event/8000"));
        var g729 = new SdpAnswer("1", "127.0.0.1", 30002, SdpCodec.G729, null).encode();
        assertTrue(g729.contains("a=fmtp:18 annexb=no\r\n"));
    }

    @Test void unsupportedSettingsCannotChangeTheSdpClock() throws Exception {
        assertThrows(SdpParseException.class,()->SdpOffer.media(offer("9","a=rtpmap:9 G722/16000\r\n"),true));
        assertThrows(SdpParseException.class,()->SdpOffer.media(offer("114","a=rtpmap:114 opus/48000/2\r\n"),false));
        assertThrows(SdpParseException.class,()->SdpOffer.media(offer("114","a=rtpmap:114 opus/48000\r\n"),true));
        var bad=offer("114 8","a=rtpmap:114 opus/48000/2\r\na=fmtp:114 useinbandfec=2\r\n");
        assertEquals(Codec.PCMA,SdpOffer.media(bad,true).select(true).codec());
        var wb=SdpOffer.media(offer("9 18",""),true).select(false);
        assertEquals(8000,wb.codec().clockRate());
        assertEquals(16000,wb.codec().pcmRate());
        assertEquals(Codec.G729,SdpOffer.media(offer("18",""),true).select(false).codec());
    }
}
