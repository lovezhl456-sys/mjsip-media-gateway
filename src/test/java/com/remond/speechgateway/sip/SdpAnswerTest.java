package com.remond.speechgateway.sip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SdpAnswerTest {

    @Test
    void buildsParseablePcmaAnswerWithTelephoneEvent() throws Exception {
        SdpAnswer answer = SdpAnswer.builder()
                .sessionId("987654321")
                .address("10.20.30.40")
                .audioPort(40_000)
                .codec(SdpCodec.PCMA)
                .telephoneEventPayloadType(101)
                .build();

        String expected = "v=0\r\n"
                + "o=speech-gateway 987654321 987654321 IN IP4 10.20.30.40\r\n"
                + "s=Speech Gateway\r\n"
                + "c=IN IP4 10.20.30.40\r\n"
                + "t=0 0\r\n"
                + "m=audio 40000 RTP/AVP 8 101\r\n"
                + "a=rtpmap:8 PCMA/8000\r\n"
                + "a=rtpmap:101 telephone-event/8000\r\n"
                + "a=fmtp:101 0-16\r\n"
                + "a=ptime:20\r\n"
                + "a=sendrecv\r\n";
        assertThat(answer.encode()).isEqualTo(expected);

        SdpOffer parsed = SdpOffer.parse(answer.encode());
        assertThat(parsed.preferredCodec()).isEqualTo(SdpCodec.PCMA);
        assertThat(parsed.telephoneEventPayloadType()).hasValue(101);
    }

    @Test
    void buildsPcmuAnswerWithoutTelephoneEvent() {
        SdpAnswer answer = SdpAnswer.builder()
                .address("192.000.002.010")
                .audioPort(20_000)
                .codec(SdpCodec.PCMU)
                .build();

        assertThat(answer.address()).isEqualTo("192.0.2.10");
        assertThat(answer.encode()).contains("m=audio 20000 RTP/AVP 0\r\n")
                .doesNotContain("telephone-event");
    }

    @Test
    void rejectsUnsafeOrUnsupportedAnswerValues() {
        assertThatThrownBy(() -> new SdpAnswer("not-a-number", "192.0.2.10", 20_000, SdpCodec.PCMU, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SdpAnswer("1", "2001:db8::1", 20_000, SdpCodec.PCMU, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SdpAnswer("1", "192.0.2.10", 0, SdpCodec.PCMU, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SdpAnswer("1", "192.0.2.10", 20_000, SdpCodec.PCMU, 13))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
