package com.remond.speechgateway.provider.atd.audio;

/** 每个回答独享的在途帧上限。只控制下一次补帧，不丢帧、不暂停、更不能代替清队。 */
public final class PlaybackWindow {
    public static final int CAPACITY=3;
    private long slowUntil=-1;
    private long nearbyUntil=-1;

    /** 回执投递超过半帧时，先恢复正常缓冲两拍，保护主线程短时繁忙的场景。 */
    public void receipt(long inputMs,long delayNs) {
        if (delayNs>=10_000_000) slowUntil=inputMs+640;
    }

    public int capacity(long inputMs,boolean cueOnset,boolean overlap) {
        if (cueOnset) return CAPACITY-1;
        if (overlap) nearbyUntil=inputMs+100;
        return inputMs<nearbyUntil && inputMs>=slowUntil ? CAPACITY-1 : CAPACITY;
    }
}
