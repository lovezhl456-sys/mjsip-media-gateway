package com.remond.speechgateway.media;

public record PcmPacket(byte[] pcm16le, int sampleRate, long timestampNs, long mediaCycle) {

    public static final long UNKNOWN_MEDIA_CYCLE = -1;

    public PcmPacket(byte[] pcm16le, int sampleRate, long timestampNs) {
        this(pcm16le, sampleRate, timestampNs, UNKNOWN_MEDIA_CYCLE);
    }

    // 只识别 G.711 的数码零。任何实际低声、底噪都不能用于改变读取节拍。
    int idlePayload() {
        if (sampleRate!=8000 || pcm16le.length!=320) return -1;
        int value=(short)((pcm16le[0]&255) | (pcm16le[1]<<8));
        if (value!=0 && Math.abs(value)!=8) return -1;
        for (int i=2;i<pcm16le.length;i+=2) {
            if (pcm16le[i]!=pcm16le[0] || pcm16le[i+1]!=pcm16le[1]) return -1;
        }
        return value==0 ? 0 : 8;
    }

    public PcmPacket {
        pcm16le = pcm16le.clone();
    }

    @Override
    public byte[] pcm16le() {
        return pcm16le.clone();
    }
}
