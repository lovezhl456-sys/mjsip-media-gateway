package com.remond.speechgateway.provider.openai;

import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** In-band boundary on the same RTP stream as speech, decoded and removed by the 9903 browser. */
final class BrowserPlaybackCue {
    static final int BANK_SIZE = 8;
    private static final int CODES = 2 * BANK_SIZE;
    static final int FRAMES = 9;
    private static final int SAMPLES = AlibabaPcmSpeech.RATE / 50;
    private static final byte[] SILENCE = new byte[SAMPLES * 2];
    private static final byte[][] TONES = new byte[CODES][];

    static {
        for (int code = 0; code < CODES; code++) {
            ByteBuffer pcm = ByteBuffer.allocate(SILENCE.length).order(ByteOrder.LITTLE_ENDIAN);
            double low = 2 * Math.PI * (900 + code % 4 * 150) / AlibabaPcmSpeech.RATE;
            double high = 2 * Math.PI * (1750 + code / 4 * 150) / AlibabaPcmSpeech.RATE;
            for (int sample = 0; sample < SAMPLES; sample++) {
                pcm.putShort((short) (6000 * (Math.sin(low * sample) + Math.sin(high * sample))));
            }
            TONES[code] = pcm.array();
        }
    }

    private BrowserPlaybackCue() {}

    static byte[] frame(int code, int index) {
        return index == 0 || index == FRAMES - 1 ? SILENCE : TONES[code];
    }
}
