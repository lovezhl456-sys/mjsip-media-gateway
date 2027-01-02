package com.remond.speechgateway.media.webrtc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class WebRtcOfferTest {
    private static final String SDP = String.join("\r\n", "v=0", "m=audio 9 UDP/TLS/RTP/SAVPF 8 0",
            "a=rtcp-mux", "a=ice-ufrag:abcd", "a=ice-pwd:" + "a".repeat(22), "a=mid:0",
            "a=setup:actpass", "a=fingerprint:sha-256 " + "AA:".repeat(31) + "FF", "a=sendrecv",
            "a=rtpmap:8 PCMA/8000", "a=rtpmap:0 PCMU/8000", "");

    @Test void supportsStaticG711AndKeepsSecretsOutOfDiagnostics() {
        var mu = WebRtcOffer.parse(SDP, "c.pem", "secret-key.pem");
        assertThat(mu.codec()).isEqualTo("PCMU");
        assertThat(mu.toString()).doesNotContain("secret", "AA:", "aaaa");
        var a = WebRtcOffer.parse(SDP.replace("SAVPF 8 0", "SAVPF 8"), "c", "k");
        assertThat(a.codec()).isEqualTo("PCMA");
        assertThat(a.codecView()).contains("RTP/AVP 8").doesNotContain("ice-pwd", "fingerprint");
    }

    @Test void selectsOnlyAdvertisedEventsAtTheNegotiatedClock() {
        String offer = SDP.replace("SAVPF 8 0", "SAVPF 8 0 110 126") + "a=rtpmap:110 telephone-event/48000\r\n"
                + "a=rtpmap:126 telephone-event/8000\r\n";
        var rtc = WebRtcOffer.parse(offer, "c", "k");
        assertThat(rtc.eventPt()).isEqualTo(126);
        assertThat(rtc.codecView()).contains("RTP/AVP 0 126", "a=rtpmap:126 telephone-event/8000")
                .doesNotContain("110", "48000");
        assertThat(WebRtcOffer.parse(offer.replace("0 110 126", "0 110"), "c", "k").eventPt()).isNull();
        assertThatThrownBy(() -> WebRtcOffer.parse(offer + "a=rtpmap:126 opus/48000\r\n", "c", "k"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsUnsupportedOrAmbiguousOffers() {
        for (var bad : List.of(SDP + "m=video 9 UDP/TLS/RTP/SAVPF 120\r\n", SDP + "a=inactive\r\n",
                SDP.replace("UDP/TLS/RTP/SAVPF", "RTP/AVP"), SDP.replace("PCMU", "opus"),
                SDP.replace("rtcp-mux", "rtcp"), SDP.replace("actpass", "active"), SDP.replace("sha-256", "sha-1"),
                SDP + "a=mid:1\r\n", SDP.replace("SAVPF 8 0", "SAVPF 111"))) {
            assertThatThrownBy(() -> WebRtcOffer.parse(bad, "c", "k")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test @org.junit.jupiter.api.Tag("media-engine")
    void dynamicOpusKeepsTheOriginalPtAndSelectsMatchingEvents() {
        String old=System.getProperty("mjsip.media.codecs");
        System.setProperty("mjsip.media.codecs","true");
        try {
            var offer=SDP.replace("SAVPF 8 0","SAVPF 123 8 0 101 110")+
                    "a=rtpmap:123 opus/48000/2\r\na=fmtp:123 minptime=10;useinbandfec=1\r\n"+
                    "a=rtpmap:110 telephone-event/48000\r\na=rtpmap:101 telephone-event/8000\r\n";
            var rtc=WebRtcOffer.parse(offer,"c","k");
            assertThat(rtc.codec()).isEqualTo("OPUS");
            assertThat(rtc.format().fec()).isTrue();
            assertThat(rtc.codecView()).contains("RTP/AVP 123 110","a=rtpmap:110 telephone-event/48000");
            assertThat(WebRtcOffer.parse(offer,"c","k",false).codec()).isEqualTo("PCMU");
            assertThatThrownBy(()->WebRtcOffer.parse(offer+"a=ptime:40\r\n","c","k")).isInstanceOf(IllegalArgumentException.class);
        } finally {
            if(old==null) System.clearProperty("mjsip.media.codecs");else System.setProperty("mjsip.media.codecs",old);
        }
    }
}
