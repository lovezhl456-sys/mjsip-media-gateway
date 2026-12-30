package com.remond.speechgateway.domain;

public enum Codec {
    PCMU(0),
    PCMA(8);

    private final int payloadType;

    Codec(int payloadType) {
        this.payloadType = payloadType;
    }

    public int payloadType() {
        return payloadType;
    }

    public static Codec parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("codec 不能为空");
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("codec 只支持 PCMU 或 PCMA", error);
        }
    }
}
