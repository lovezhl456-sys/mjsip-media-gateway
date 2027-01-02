package com.remond.speechgateway.media.engine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 输入识别与双轨录音共用相同的逐样本转换。 */
public final class G711 {
    private G711() {}

    /** 与电话线路相同的 Media Core 编码表，输入为小端 PCM16。 */
    public static byte[] encode(byte[] pcm, int type) {
        if (pcm.length != 320 || (type != 0 && type != 8)) throw new IllegalArgumentException("G.711 frame");
        byte[][] table = type == 0
                ? org.restcomm.media.core.codec.g711.ulaw.EncoderData.muLawCompressTable
                : org.restcomm.media.core.codec.g711.alaw.EncoderData.aLawCompressTable;
        byte[] payload = new byte[160];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = table[pcm[i * 2 + 1] & 255][pcm[i * 2] & 255];
        }
        return payload;
    }

    public static byte[] decode(byte[] payload, int type) {
        if (type!=0 && type!=8) throw new IllegalArgumentException("G.711 PT");
        ByteBuffer pcm = ByteBuffer.allocate(payload.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (byte encoded : payload) {
            int value = Byte.toUnsignedInt(encoded);
            if (type == 0) {
                value ^= 0xff;
                int magnitude = (((value & 15) << 3) + 132) << ((value >>> 4) & 7);
                pcm.putShort((short) ((value & 128) == 0 ? magnitude - 132 : 132 - magnitude));
            } else {
                value ^= 0x55;
                int segment = (value >>> 4) & 7;
                int magnitude = (value & 15) << 4;
                magnitude = segment == 0 ? magnitude + 8 : (magnitude + 264) << (segment - 1);
                pcm.putShort((short) ((value & 128) == 0 ? -magnitude : magnitude));
            }
        }
        return pcm.array();
    }
}
