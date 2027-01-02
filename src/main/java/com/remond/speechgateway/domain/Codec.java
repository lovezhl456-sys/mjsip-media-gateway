package com.remond.speechgateway.domain;

import java.util.Locale;

/** payloadType 仅是出站建议值。动态 PT 以本次协商结果为准。 */
public enum Codec {
    PCMU(0,8000,8000),
    PCMA(8,8000,8000),
    G722(9,8000,16000),
    G729(18,8000,8000),
    OPUS(111,48000,16000);

    private final int payloadType, clock, pcm;
    Codec(int payloadType,int clock,int pcm) {
        this.payloadType=payloadType;
        this.clock=clock;
        this.pcm=pcm;
    }
    public int payloadType(){return payloadType;}
    public int clockRate(){return clock;}
    public int pcmRate(){return pcm;}
    public boolean extension(){return this!=PCMU && this!=PCMA;}

    public static Codec parse(String value) {
        if (value==null) throw new IllegalArgumentException("codec 不能为空");
        try {return valueOf(value.trim().toUpperCase(Locale.ROOT));}
        catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("codec 只支持 PCMU、PCMA、G722、G729 或 OPUS", error);
        }
    }
}
