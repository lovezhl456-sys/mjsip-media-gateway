package com.remond.speechgateway.media.engine;

import java.util.Arrays;

/** 用连续两秒窗的低延迟包估计时钟斜率。忽略单个迟包，不把路径台阶当成永久漂移。 */
final class PlayoutClock {
    private static final long WINDOW_MS=2000;
    private final long[] minimum=new long[6];
    private final int[] slopes=new int[5];
    private long from=Long.MIN_VALUE,low;
    private int size,ppm,debt;
    private long adjustment;

    void reset() {
        from=Long.MIN_VALUE;
        ppm=debt=size=0;
    }

    void sample(long mediaMs,long arrivalNs) {
        if(from==Long.MIN_VALUE || mediaMs-from>=2*WINDOW_MS) {
            reset();
            from=mediaMs;
            low=Long.MAX_VALUE;
        }
        if(mediaMs<from) return;
        if(mediaMs-from>=WINDOW_MS) {
            if(size==minimum.length) {
                System.arraycopy(minimum,1,minimum,0,--size);
            }
            minimum[size++]=low;
            from+=WINDOW_MS;
            low=Long.MAX_VALUE;
            estimate();
        }
        low=Math.min(low,arrivalNs-mediaMs*1_000_000L);
    }

    private void estimate() {
        if(size<3) return;
        int n=0;
        for(int i=1;i<size;i++) {
            long change=minimum[i]-minimum[i-1];
            if(Math.abs(change)>WINDOW_MS*2000) {
                // 到包基准移动超过 2,000 ppm，重新建立稳定窗口。
                minimum[0]=minimum[size-1];
                size=1;
                ppm=debt=0;
                return;
            }
            slopes[n++]=(int)(change/WINDOW_MS);
        }
        Arrays.sort(slopes,0,n);
        int median=(slopes[(n-1)/2]+slopes[n/2])/2;
        int spread=slopes[n-1]-slopes[0];
        long combined=(minimum[size-1]-minimum[0])/(n*WINDOW_MS);
        if(spread>600 || Math.abs(combined)<35 || Math.abs(median-combined)>120) {
            ppm=debt=0;
            return;
        }
        // 低速发送端在校准期已消耗了一部分缓存，加回估计漂移并留 1 ms 量化余量。
        if(ppm==0 && combined>0) debt=(int)Math.min(5_000_000,combined*WINDOW_MS*size+1_000_000);
        ppm=Math.clamp(combined,-1500,1500);
    }

    int ppm(){return ppm;}
    long adjustmentMs(){return adjustment;}

    /** 单位是相对每秒的百万分之一，20 ms 积分到 1 ms 后才交给重叠相加器。 */
    int adjust(boolean canShrink) {
        debt=Math.clamp(debt+20*ppm,-2_000_000,5_000_000);
        int delta=debt>=1_000_000?1:debt<=-1_000_000 && canShrink?-1:0;
        debt-=delta*1_000_000;
        adjustment+=delta;
        return delta;
    }
}
