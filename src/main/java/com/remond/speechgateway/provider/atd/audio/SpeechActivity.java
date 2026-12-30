package com.remond.speechgateway.provider.atd.audio;

/** 位置是上行媒体毫秒，时间戳来自原始包。追踪只写区间边界，不将帧结果当作判停。 */
public final class SpeechActivity {
    @FunctionalInterface public interface Marker {
        void edge(String kind,long position,long atNs,long owner);
    }
    private final Marker marker;
    private int voiced,quiet,segments;
    private long startNs,stopNs,owner;
    private boolean active;
    public SpeechActivity(Marker marker) { this.marker=marker; }

    public boolean frame(boolean voice,long end,long timestampNs,long turn) {
        if (voice) {
            quiet=0;
            if (voiced==0) startNs=timestampNs;
            voiced=Math.min(2,voiced+1);
            if (!active && voiced==2) {
                active=true;
                owner=turn;
                if (++segments<=128) marker.edge("vad_start",end-40,startNs,owner);
                else if (segments==129) marker.edge("vad_limit",end,timestampNs,owner);
            }
        } else {
            voiced=0;
            if (active) {
                if (quiet++==0) stopNs=timestampNs;
                if (quiet==3) {
                    active=false;
                    if (segments<=128) marker.edge("vad_end",end-60,stopNs,owner);
                }
            }
        }
        return active;
    }

    public boolean active() { return active; }
}
