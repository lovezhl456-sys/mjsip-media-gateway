package com.remond.speechgateway.media.engine;

final class Pcm {
    private Pcm() {}
    static byte[] pack(short[] s) {
        byte[] out=new byte[2*s.length];
        for (int i=0; i<s.length; i++) {
            out[2*i]=(byte)s[i];
            out[2*i+1]=(byte)(s[i] >> 8);
        }
        return out;
    }
    static short[] unpack(byte[] data) {
        short[] out=new short[data.length/2];
        for (int i=0;i<out.length;i++) out[i]=(short)((data[i*2]&255) | data[i*2+1]<<8);
        return out;
    }

    static short mix(short a,short b,int pos,int size) {
        return (short)((a*(size-pos)+b*pos)/size);
    }
}
