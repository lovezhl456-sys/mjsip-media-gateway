package com.remond.speechgateway.media.signal;

import java.util.Map;

/** 单条媒体腿的单调时钟耗时。每倍程八桶，分位数取桶上界，峰值和超预算次数不做近似。 */
public final class FrameCost {
    private final long[] samples=new long[161];
    private long count,peak,over;

    public synchronized void elapsed(long nanoseconds) {
        long us=Math.max(1,(nanoseconds+999)/1000);
        int exponent=Math.max(0,60-Long.numberOfLeadingZeros(us));
        int bucket=(int)Math.min(samples.length-1,exponent*8+(us>>exponent));
        samples[bucket]++;
        peak=Math.max(peak,us);
        count++;
        if(nanoseconds>20_000_000L) over++;
    }

    private long percentile(int q) {
        long remain=count-(count*(100-q))/100;
        for(int i=0;i<samples.length-1;i++) {
            remain-=samples[i];
            if(remain<=0) {
                int exponent=Math.max(0,i/8-1);
                return Math.min(peak,((i-8L*exponent+1)<<exponent)-1);
            }
        }
        return peak;
    }

    public synchronized void snapshot(Map<String,Long> target,String stage) {
        if(count==0) return;
        target.put(stage+"Count",count);
        target.put(stage+"P95Us",percentile(95));
        target.put(stage+"P99Us",percentile(99));
        target.put(stage+"PeakUs",peak);
        target.put(stage+"Over20Ms",over);
    }
}
