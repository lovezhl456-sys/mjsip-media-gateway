package com.remond.speechgateway.media.engine;

import java.util.Arrays;

/** 仅使用收包单调时间和展开的 RTP 时钟。迟包在舍弃前也计入分布。 */
final class DelayTarget {
    private final int floor;
    private int target,count,offset,steady;
    private final int[] recent = new int[128], sorted = new int[128];
    private long originRtp,originNs,lastRtp,lastNs;
    private double jitter;
    private long raisedAt=Long.MIN_VALUE,returns,returnMs;
    private int fecReserve,burstHold;

    DelayTarget(int initial) {
        floor=Math.clamp(initial,20,140);
        reset();
    }

    void reset() {
        count=offset=steady=fecReserve=burstHold=0;
        target=floor;
        raisedAt=Long.MIN_VALUE;
        jitter=0;
    }

    void sample(long rtpMs,long arrivalNs) {
        if (count==0) {
            originRtp=lastRtp=rtpMs;
            originNs=lastNs=arrivalNs;
        }
        double delta=(arrivalNs-lastNs)*1e-6-(rtpMs-lastRtp);
        jitter+=(Math.abs(delta)-jitter)/16;
        lastNs=arrivalNs;
        lastRtp=rtpMs;
        long shift=(arrivalNs-originNs)/1_000_000L-(rtpMs-originRtp);
        recent[offset++ & 127]=Math.clamp(shift,-60000,60000);
        count=Math.min(count+1,recent.length);
        if(fecReserve>0) fecReserve--;
        if(count<8 || (offset&3)!=0) return;
        System.arraycopy(recent,0,sorted,0,count);
        Arrays.sort(sorted,0,count);

        // 近期尾部至少要重复出现。持续路径台阶在新基准稳定后只保留短窗，
        // 避免把同一条路径的固定时延重复加到缓冲上。
        int bottom=sorted[(count-1)/20];
        int top=sorted[(count-1)*98/100];
        int spread=top-bottom;
        int high=0;
        for(int i=count-1;i>=0 && sorted[i]>bottom+20;i--) high++;
        // 增加两拍以上的代价只给反复出现的长尾。单次尖峰由短缺口补偿承接。
        if(count==recent.length && high<=4 && spread>floor+40) spread=sorted[(count-1)*95/100]-bottom;
        if(count>=24 && spread>20) {
            int lo=Integer.MAX_VALUE,hi=Integer.MIN_VALUE;
            for(int i=1;i<=24;i++) {
                int v=recent[(offset-i)&127];
                lo=Math.min(v,lo);
                hi=Math.max(v,hi);
            }
            if(hi-lo<=12 && (lo-bottom>20 || high<4 && count==recent.length)) spread=hi-lo;
        }
        // 整个近期窗口都在一拍内时，额外的量化余量反而会切开稳定的有声帧。
        // 只要有包超过一拍就保留原长尾策略，已观测到的 FEC 需求仍可独立预留。
        int desired=spread<=floor && high==0 ? floor : Math.clamp(((spread+14)/10)*10,floor,140);
        if(burstHold>0) burstHold-=4;
        if(high>=20 && spread>35 && count>=80) burstHold=140;
        if(burstHold>0) desired=Math.max(desired,target-10);
        if(fecReserve>0) desired=Math.max(desired,Math.min(140,floor+20));
        if(desired>target) {
            raise(desired);
        } else if(desired+8<=target) {
            if(++steady>=(burstHold>0 || high>=4?16:6)) {
                target=Math.max(desired,target-10);
                steady=0;
                if(target==floor && raisedAt!=Long.MIN_VALUE) {
                    // RTP 包长不一定为 20 ms，记录同一段到包单调时钟上的实际历时。
                    returnMs=Math.max(0,(lastNs-raisedAt)/1_000_000L);
                    raisedAt=Long.MIN_VALUE;
                    returns++;
                }
            }
        } else steady=0;
    }

    private void raise(int value) {
        if(value>floor && target==floor) raisedAt=lastNs;
        target=value;
        steady=0;
    }

    void starving() {raise(Math.min(140,target+10));}
    void reserveFollowing() {
        fecReserve=120;
        raise(Math.max(target,Math.min(140,floor+20)));
    }
    int reservationMs(){return fecReserve>0?Math.min(20,140-floor):0;}
    int restartMs(){return Math.min(target,Math.max(floor,60));}
    int ms(){return target;}
    boolean raised(){return target>floor;}
    long returns(){return returns;}
    long lastReturnMs(){return returnMs;}
    int jitterTenths(){return (int)Math.round(jitter*10);}
}
