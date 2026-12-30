package com.remond.speechgateway.media;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 输入识别与双轨录音共用相同的逐样本转换。 */
final class G711 {
    private G711() {}

    static byte[] decode(byte[] payload, int type) {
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
