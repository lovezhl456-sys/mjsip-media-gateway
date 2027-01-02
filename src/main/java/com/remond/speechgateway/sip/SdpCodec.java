package com.remond.speechgateway.sip;

/** 支持的 SDP 音频编码。Opus 的 PT 以每次协商结果为准。 */
public enum SdpCodec {
    PCMU(0, "PCMU"),
    PCMA(8, "PCMA"),
    G722(9,"G722"), G729(18,"G729"), OPUS(111,"opus");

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
            case 9 -> G722;
            case 18 -> G729;
            default -> throw new IllegalArgumentException("unsupported static audio payload type " + payloadType);
        };
    }
}
