package com.remond.speechgateway.sip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class SdpOfferTest {
    @Test
    void explicitAdjacentRtcpOnlyOnLocalAiAnswers() throws Exception {
        var offer = validOffer("m=audio 16384 RTP/AVP 0 101", "a=rtpmap:0 PCMU/8000",
                "a=rtpmap:101 telephone-event/8000", "a=rtcp:16385", "a=sendrecv");
        assertThat(SdpOffer.parseLocalAnswer(offer).audioPort()).isEqualTo(16384);
        assertThatThrownBy(() -> SdpOffer.parse(offer)).isInstanceOf(SdpParseException.class);
        var javaAnswer = offer.replace("rtcp:16385", "rtcp:16385 IN IP4 127.0.0.1");
        assertThat(SdpOffer.parseLocalAnswer(javaAnswer).audioPort()).isEqualTo(16384);
        assertThatThrownBy(() -> SdpOffer.parse(javaAnswer)).isInstanceOf(SdpParseException.class);
        for (String bad : List.of("rtcp:16388 IN IP4 127.0.0.1", "rtcp-mux", "rtcp:16387", "rtcp:16385 IN IP4 192.0.2.5", "rtcp:16385\r\na=rtcp:16385")) {
            assertThatThrownBy(() -> SdpOffer.parseLocalAnswer(offer.replace("rtcp:16385", bad)))
                    .isInstanceOf(SdpParseException.class);
        }
    }


    @Test
    void parsesFreeSwitchOfferAndRetainsPreferenceOrder() throws Exception {
        String offerText = validOffer(
                "m=audio 16384 RTP/AVP 8 0 101 13",
                "a=rtpmap:8 PCMA/8000",
                "a=rtpmap:0 PCMU/8000",
                "a=rtpmap:101 telephone-event/8000",
                "a=fmtp:101 0-16",
                "a=rtpmap:13 CN/8000",
                "a=ptime:20",
                "a=sendrecv");

        SdpOffer offer = SdpOffer.parse(offerText);

        assertThat(offer.connectionAddress()).isEqualTo("192.0.2.10");
        assertThat(offer.audioPort()).isEqualTo(16_384);
        assertThat(offer.payloadTypes()).containsExactly(8, 0, 101, 13);
        assertThat(offer.codecs()).containsExactly(SdpCodec.PCMA, SdpCodec.PCMU);
        assertThat(offer.preferredCodec()).isEqualTo(SdpCodec.PCMA);
        assertThat(offer.telephoneEventPayloadType()).hasValue(101);
        assertThat(offer.ptimeMillis()).isEqualTo(20);
    }

    @Test
    void audioConnectionAndDirectionOverrideSessionValues() throws Exception {
        String offerText = "v=0\n"
                + "o=FreeSWITCH 1 2 IN IP4 10.0.0.1\n"
                + "s=FreeSWITCH\n"
                + "c=IN IP4 10.0.0.1\n"
                + "t=0 0\n"
                + "a=sendonly\n"
                + "m=video 50000 RTP/AVP 96\n"
                + "c=IN IP4 10.0.0.2\n"
                + "a=rtpmap:96 VP8/90000\n"
                + "m=audio 20000 RTP/AVP 8\n"
                + "c=IN IP4 192.0.2.44\n"
                + "a=rtpmap:8 PCMA/8000/1\n"
                + "a=sendrecv\n";

        SdpOffer offer = SdpOffer.parse(offerText);

        assertThat(offer.connectionIp()).isEqualTo("192.0.2.44");
        assertThat(offer.ptimeMs()).isEqualTo(20);
        assertThat(offer.telephoneEventPayloadType()).isEmpty();
    }

    @Test
    void rejectsUnsupportedOrAmbiguousOffers() {
        List<String> invalidOffers = List.of(
                "v=0\r\no=- 1 1 IN IP6 2001:db8::1\r\ns=x\r\nc=IN IP6 2001:db8::1\r\nt=0 0\r\nm=audio 10000 RTP/AVP 0\r\n",
                validOffer("m=audio 10000 RTP/SAVP 0", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 111", "a=rtpmap:111 opus/48000/2", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=recvonly"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=ptime:30", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0 13", "a=rtpmap:13 telephone-event/8000", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=rtpmap:0 PCMA/8000", "a=sendrecv"),
                validOfferWithConnection("0.0.0.0", "m=audio 10000 RTP/AVP 0", "a=sendrecv"),
                validOffer("m=audio 0 RTP/AVP 0", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0 0", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0 101 102",
                        "a=rtpmap:101 telephone-event/8000",
                        "a=rtpmap:102 telephone-event/8000",
                        "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=rtpmap:101 telephone-event/8000", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=rtcp:25000 IN IP4 192.0.2.10", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=rtcp-mux", "a=sendrecv"),
                validOffer("m=audio 10000 RTP/AVP 0", "a=sendrecv",
                        "m=audio 10002 RTP/AVP 8", "a=sendrecv"),
                "v=0\ro=- 1 1 IN IP4 192.0.2.1");

        invalidOffers.forEach(offer -> assertThatThrownBy(() -> SdpOffer.parse(offer))
                .as(offer)
                .isInstanceOf(SdpParseException.class));
    }

    static String validOffer(String... mediaLines) {
        return validOfferWithConnection("192.0.2.10", mediaLines);
    }

    static String validOfferWithConnection(String connection, String... mediaLines) {
        return String.join("\r\n",
                "v=0",
                "o=- 1 1 IN IP4 " + connection,
                "s=test",
                "c=IN IP4 " + connection,
                "t=0 0",
                String.join("\r\n", mediaLines),
                "");
    }
}
