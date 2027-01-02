package com.remond.speechgateway.sip;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import java.util.Objects;
import java.util.OptionalInt;

/** 网关返回的单路 sendrecv IPv4 RTP/AVP SDP answer。 */
public final class SdpAnswer {

    private final String sessionId;
    private final String address;
    private final int audioPort;
    private final SdpCodec codec;
    private final Integer telephoneEventPayloadType;

    public SdpAnswer(
            String sessionId,
            String address,
            int audioPort,
            SdpCodec codec,
            Integer telephoneEventPayloadType) {
        this.sessionId = validateSessionId(sessionId);
        this.address = validateAddress(address);
        if (audioPort < 1 || audioPort > 65_535) {
            throw new IllegalArgumentException("sdp: audio port must be between 1 and 65535");
        }
        this.audioPort = audioPort;
        this.codec = Objects.requireNonNull(codec, "codec");
        if (telephoneEventPayloadType != null
                && (telephoneEventPayloadType < 96 || telephoneEventPayloadType > 127
                || telephoneEventPayloadType == codec.payloadType())) {
            throw new IllegalArgumentException("sdp: telephone-event must use a distinct dynamic payload type");
        }
        this.telephoneEventPayloadType = telephoneEventPayloadType;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String encode() {
        StringBuilder answer = new StringBuilder(320);
        answer.append("v=0\r\n")
                .append("o=speech-gateway ").append(sessionId).append(' ').append(sessionId)
                .append(" IN IP4 ").append(address).append("\r\n")
                .append("s=Speech Gateway\r\n")
                .append("c=IN IP4 ").append(address).append("\r\n")
                .append("t=0 0\r\n")
                .append("m=audio ").append(audioPort).append(" RTP/AVP ").append(codec.payloadType());
        if (telephoneEventPayloadType != null) {
            answer.append(' ').append(telephoneEventPayloadType);
        }
        var profile = CodecProfile.of(Codec.valueOf(codec.name()), codec.payloadType(), null);
        answer.append("\r\n").append(profile.mapping()).append("\r\n");
        String parameters = profile.parameters(true);
        if (!parameters.isEmpty()) answer.append(parameters).append("\r\n");
        if (telephoneEventPayloadType != null) {
            answer.append("a=rtpmap:").append(telephoneEventPayloadType)
                    .append(" telephone-event/8000\r\n")
                    .append("a=fmtp:").append(telephoneEventPayloadType).append(" 0-16\r\n");
        }
        return answer.append("a=ptime:20\r\n")
                .append("a=sendrecv\r\n")
                .toString();
    }

    public String sessionId() {
        return sessionId;
    }

    public String address() {
        return address;
    }

    public int audioPort() {
        return audioPort;
    }

    public SdpCodec codec() {
        return codec;
    }

    public Integer telephoneEventPayloadTypeOrNull() {
        return telephoneEventPayloadType;
    }

    public OptionalInt telephoneEventPayloadType() {
        return telephoneEventPayloadType == null
                ? OptionalInt.empty() : OptionalInt.of(telephoneEventPayloadType);
    }

    public int ptimeMillis() {
        return SdpOffer.REQUIRED_PTIME_MILLIS;
    }

    @Override
    public String toString() {
        return encode();
    }

    private static String validateSessionId(String value) {
        Objects.requireNonNull(value, "sessionId");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("sdp: session ID is empty");
        }
        for (int index = 0; index < value.length(); index++) {
            if (value.charAt(index) < '0' || value.charAt(index) > '9') {
                throw new IllegalArgumentException("sdp: session ID must contain digits only");
            }
        }
        return value;
    }

    private static String validateAddress(String value) {
        Objects.requireNonNull(value, "address");
        try {
            return SdpOffer.canonicalUsableIpv4(value);
        } catch (SdpParseException exception) {
            throw new IllegalArgumentException(exception.getMessage(), exception);
        }
    }

    public static final class Builder {
        private String sessionId = "1";
        private String address;
        private int audioPort;
        private SdpCodec codec;
        private Integer telephoneEventPayloadType;

        private Builder() {
        }

        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        public Builder address(String address) {
            this.address = address;
            return this;
        }

        public Builder audioPort(int audioPort) {
            this.audioPort = audioPort;
            return this;
        }

        public Builder codec(SdpCodec codec) {
            this.codec = codec;
            return this;
        }

        public Builder telephoneEventPayloadType(Integer telephoneEventPayloadType) {
            this.telephoneEventPayloadType = telephoneEventPayloadType;
            return this;
        }

        public SdpAnswer build() {
            return new SdpAnswer(sessionId, address, audioPort, codec, telephoneEventPayloadType);
        }
    }
}
