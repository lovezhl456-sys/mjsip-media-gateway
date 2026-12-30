package com.remond.speechgateway.provider.atd.audio;

/**
 * 给窄带判轮器的弱声副本。需要在播放中先听到连续三帧有声的原音，
 * 绝不放大送给识别、回声判断和近端活动判断的原始窗口。
 */
public final class OverlapLevel {
    private int voiced, quiet, age, boost=1;
    private boolean strong;

    public byte[] detector(byte[] pcm,boolean playing) {
        if (!playing && boost==1 && !strong) { voiced=quiet=0; return pcm; }
        int peak=0,sum=0;
        for (int i=0;i<pcm.length;i+=2) {
            int v=Math.abs(sample(pcm,i));
            peak=Math.max(peak,v);
            sum+=v;
        }
        int level=sum/(pcm.length/2);
        if (level<56) {
            voiced=0;
            if (++quiet>=16) reset();
            return pcm;
        }
        quiet=0;
        if (level>=1000 || peak>5500 || ++age>240) {
            strong=true;
            boost=1;
        }
        if (strong) return pcm;
        voiced=level>=115 ? voiced+1 : 0;
        if (boost==1 && (voiced<3 || !playing)) return pcm;
        boost=Math.min(5,boost+1);
        byte[] normalized=new byte[pcm.length];
        for (int i=0;i<pcm.length;i+=2) {
            int value=sample(pcm,i)*boost;
            normalized[i]=(byte)value;
            normalized[i+1]=(byte)(value>>8);
        }
        return normalized;
    }
    private static int sample(byte[] bytes,int index) {return (short)((bytes[index]&255)|bytes[index+1]<<8);}
    private void reset() {voiced=quiet=age=0; strong=false; boost=1;}
}
