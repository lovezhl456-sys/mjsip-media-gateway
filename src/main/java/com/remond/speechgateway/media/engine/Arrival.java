package com.remond.speechgateway.media.engine;

import java.nio.ByteBuffer;
import org.restcomm.media.core.rtp.RtpPacket;

/** 与 UDP 复用缓冲解耦。跳过 CSRC、扩展以及 RTP 尾填充。 */
record Arrival(long ssrc, int sequence, long timestamp, boolean marker, byte[] data, long at, int halves) {
    Arrival(long ssrc,int sequence,long timestamp,boolean marker,byte[] data,long at) {
        this(ssrc,sequence,timestamp,marker,data,at,3);
    }
    static Arrival copy(RtpPacket packet,long at) {
        ByteBuffer b=packet.getBuffer().duplicate();
        int end=b.limit();
        if (end<12 || (b.get(0)&0xc0)!=0x80) return null;
        int flags=Byte.toUnsignedInt(b.get(0)), offset=12+4*(flags&15);
        if ((flags&16)!=0) {
            if (end<offset+4) return null;
            offset+=4+4*Short.toUnsignedInt(b.getShort(offset+2));
        }
        if ((flags&32)!=0) {
            int padding=Byte.toUnsignedInt(b.get(end-1));
            if (padding==0) return null;
            end-=padding;
        }
        if (end<=offset || end-offset>1275) return null;
        byte[] bytes=new byte[end-offset];
        b.get(offset,bytes);
        return new Arrival(Integer.toUnsignedLong(b.getInt(8)),Short.toUnsignedInt(b.getShort(2)),
                Integer.toUnsignedLong(b.getInt(4)),(b.get(1)&128)!=0,bytes,at);
    }
}
