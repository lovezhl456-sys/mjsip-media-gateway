package com.remond.speechgateway.media.engine;

/**
 * 以 20 ms 为固定输出。每次在相关性最高的两段之间做重叠相加，
 * 最多增减 2 ms。跨包保留未播放的样本和来源，不丢整段有声帧。
 */
final class TimeScaler {
    private final int ms, step;
    private final short[] queue;
    private int count;
    private AudioOrigin origin=AudioOrigin.ORIGINAL;

    TimeScaler(int rate) {
        ms=rate/1000;
        step=20*ms;
        queue=new short[3*step];
    }

    void reset(){count=0;origin=AudioOrigin.ORIGINAL;}
    boolean ready(){return count>=step;}
    int remainingMs(){return count/ms;}
    AudioOrigin origin(){return origin;}

    void append(short[] frame, AudioOrigin kind, int adjustMs) {
        if (frame.length!=step || count>=step || Math.abs(adjustMs)>2)
            throw new IllegalArgumentException("音频伸缩步长错误");
        if (count==0 || kind!=AudioOrigin.ORIGINAL) origin=kind;
        int delta=ms*adjustMs;
        if (delta==0) {
            System.arraycopy(frame,0,queue,count,step);
            count+=step;
            return;
        }
        int window=ms*4;
        int cut=0;
        double best=Double.POSITIVE_INFINITY;
        for (int at=ms*4;at<=ms*13;at+=Math.max(1,ms/4)) {
            double cost=0;
            for (int i=0;i<window;i++) {
                double d=frame[at+i]-frame[at+i-delta];
                cost+=d*d;
            }
            if (cost<best) { best=cost; cut=at; }
        }
        System.arraycopy(frame,0,queue,count,cut);
        for (int i=0;i<window;i++)
            queue[count+cut+i]=Pcm.mix(frame[cut+i],frame[cut+i-delta],i+1,window);
        int start=cut+window;
        System.arraycopy(frame,start-delta,queue,count+start,step+delta-start);
        count+=step+delta;
    }

    short[] take(AudioOrigin tail) {
        if (!ready()) throw new IllegalStateException("未满一帧");
        short[] result=new short[step];
        System.arraycopy(queue,0,result,0,step);
        count-=step;
        System.arraycopy(queue,step,queue,0,count);
        origin=count==0 ? AudioOrigin.ORIGINAL:tail;
        return result;
    }
}
