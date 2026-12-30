package com.remond.speechgateway.provider.atd.audio;

/** 单声道 24 kHz PCM16LE。只跳过已确认为底噪的一整帧，保留至少 10 ms 低音量过渡。 */
public final class FirstAudio {
    private static final int FRAME_BYTES=960;
    private FirstAudio() {}

    public static int offset(byte[] pcm) {
        if (pcm.length<2*FRAME_BYTES || (pcm.length&1)!=0) return 0;
        for (int i=0; i<FRAME_BYTES+FRAME_BYTES/2; i+=2) {
            int amplitude=Math.abs((short)((pcm[i]&255)|(pcm[i+1]<<8)));
            if (amplitude>(i<FRAME_BYTES ? 8 : 24)) return 0;
        }
        // 整段都很轻时，宁可完整播放；纯静音由原故障恢复路径处理。
        for (int i=FRAME_BYTES+FRAME_BYTES/2; i<pcm.length; i+=2)
            if (Math.abs((short)((pcm[i]&255)|(pcm[i+1]<<8)))>=328) return FRAME_BYTES;
        return 0;
    }
}
