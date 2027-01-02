package com.remond.speechgateway.media.dsp;

import java.util.Map;

/** Java 电话前端。每通独立 VAD 状态、回声滤波器与 AGC2。与媒体回调串行释放。 */
public final class AcousticProcessor implements AutoCloseable {
    public enum Mode {
        OFF, MONITOR, BALANCED;
        public static Mode configured() {
            return switch (System.getProperty("mjsip.media.frontend","off")) {
                case "balanced" -> BALANCED;
                case "monitor" -> MONITOR;
                default -> OFF;
            };
        }
    }
    private static final byte[] QUIET=new byte[320];
    private long handle;
    private final Mode mode;
    private final int maxGainDb;
    private byte[] reference=QUIET;
    private long sentAt=-10000;
    private long scores, positives, processed, peakUs, echoCuts, preserved, synthetic, fallback, clipped;
    private int lastProbability=-1;
    private final long[] duration=new long[201];

    public AcousticProcessor(Mode mode) {
        this(mode,Math.clamp(Integer.getInteger("mjsip.media.agcMaxDb",12),0,12));
    }

    AcousticProcessor(Mode mode,int gainLimit) {
        if(gainLimit<0 || gainLimit>12) throw new IllegalArgumentException("增益上限必须在 0 到 12 dB");
        this.mode=mode;
        maxGainDb=mode==Mode.BALANCED?gainLimit:0;
        if (mode==Mode.OFF) return;
        try {
            if (NativeMedia.available()) handle=createWithGain(maxGainDb);
        } catch (LinkageError | RuntimeException failed) {
            handle=0;
        }
        if (handle==0) fallback++;
    }

    public synchronized int probabilityPermille() {return handle==0?-1:lastProbability;}
    public synchronized boolean ready(){return handle!=0;}
    public synchronized void sent(byte[] data,long now) {
        if (handle==0 || data.length!=320) return;
        reference=data.clone();
        sentAt=now;
    }

    /** 保留近端原音。只有参考有效且残差明显更小时才采用自适应滤波结果。 */
    public synchronized byte[] echo(byte[] raw, byte[] projected,long now,boolean real) {
        if (handle==0 || mode!=Mode.BALANCED || !real || raw.length!=320) return projected;
        byte[] far=reference;
        reference=QUIET;
        if (now-sentAt>240 || now<sentAt) return projected;
        byte[] result=new byte[320];
        if (!cancel(handle,raw,far,result)) {fallback++;return projected;}
        if (raw!=projected) return projected;
        double input=0,output=0,residual=0,cross=0;
        for(int i=0;i<320;i+=2) {
            double x=(short)((raw[i]&255) | raw[i+1]<<8);
            double y=(short)((result[i]&255) | result[i+1]<<8);
            input+=x*x;
            output+=y*y;
            residual+=(x-y)*(x-y);
            cross+=x*(x-y);
        }
        // 近端能量占优时不给自适应滤波器替换权，避免双讲时擦掉较弱的一方。
        if (input>160*30*30 && output<input*.30 && cross>0 && cross*cross>.78*input*residual) {
            echoCuts++;
            return result;
        }
        preserved++;
        return raw;
    }

    /** 原波形供低延迟检测，增益只施加在交给转写的副本上。 */
    public synchronized byte[] speech(byte[] pcm,boolean real,boolean echo) {
        if (handle==0 || pcm.length!=640) return pcm;
        boolean eligible=real && !echo;
        if (!real) synthetic++;
        boolean gain=eligible && maxGainDb>0;
        byte[] copy=gain?pcm.clone():pcm;
        long start=System.nanoTime();
        float score=process(handle,copy,gain,eligible);
        long us=(System.nanoTime()-start)/1000;
        duration[(int)Math.min(duration.length-1,us/25)]++;
        peakUs=Math.max(peakUs,us);
        processed++;
        if (!Float.isFinite(score) || score< -1) {
            fallback++;
            close();
            return pcm;
        }
        if (eligible && score>=0) {
            scores++;
            lastProbability=Math.round(score*1000);
            if (score>.5) positives++;
        } else if (!eligible) lastProbability=-1;
        if (gain) for(int i=0;i<640;i+=2)
            if(Math.abs((short)((copy[i]&255)|copy[i+1]<<8))>=32635)clipped++;
        return copy;
    }

    public synchronized Map<String,Long> metrics() {
        long n=0,p95=0;
        for(int i=0;i<duration.length;i++) {
            n+=duration[i];
            if(n*100>=processed*95) {p95=processed==0?0:Math.min(peakUs,(i+1)*25L);break;}
        }
        return Map.ofEntries(Map.entry("mode",(long)mode.ordinal()),Map.entry("ready",handle!=0?1L:0L),
                Map.entry("agcMaxDb",(long)maxGainDb),Map.entry("tinyBlocks",scores),Map.entry("tinySpeech",positives),
                Map.entry("tinyPermille",(long)lastProbability),Map.entry("frames",processed),
                Map.entry("synthetic",synthetic),Map.entry("aecFrames",echoCuts),
                Map.entry("nearKept",preserved),Map.entry("fallback",fallback),Map.entry("agcLimit",clipped),
                Map.entry("p95Us",p95),Map.entry("peakUs",peakUs));
    }

    @Override public synchronized void close() {
        if (handle!=0) {
            release(handle);
            handle=0;
        }
        reference=QUIET;
    }
    private static native long createWithGain(int maxGainDb);
    private static native float process(long handle,byte[] pcm,boolean gain,boolean eligible);
    private static native boolean cancel(long handle,byte[] near,byte[] far,byte[] out);
    private static native void release(long handle);
}
