package com.remond.speechgateway.sip;

/** 首版电话侧支持的静态 RTP G.711 payload。 */
public enum SdpCodec {
    PCMU(0, "PCMU"),
    PCMA(8, "PCMA");

    private final int payloadType;
    private final String encodingName;

    SdpCodec(int payloadType, String encodingName) {
        this.payloadType = payloadType;
        this.encodingName = encodingName;
    }

    public int payloadType() {
        return payloadType;
    }

    public String encodingName() {
        return encodingName;
    }

    public static SdpCodec fromPayloadType(int payloadType) {
        return switch (payloadType) {
            case 0 -> PCMU;
            case 8 -> PCMA;
            default -> throw new IllegalArgumentException("unsupported G.711 payload type " + payloadType);
        };
    }
}
