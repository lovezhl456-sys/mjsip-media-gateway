package com.remond.speechgateway.provider.atd.control;

import java.util.Arrays;

/** 每通只保留最近一个识别窗口及判轮落后余量，按音频位置切片，禁止读下一句话。 */
final class AudioHistory {
    static final int FRAME=640;
    private static final int LIMIT_MS=90_000;
    private final byte[][] frames=new byte[(LIMIT_MS+3200)/20][];
    private long now;

    long now() { return now; }
    int append(byte[] pcm) {
        if (pcm.length!=FRAME) throw new IllegalArgumentException("16k 输入帧长度错误");
        frames[index(now)]=pcm;
        now+=20;
        return level(pcm,0);
    }

    private int index(long ms) { return (int)(ms/20%frames.length); }

    // 只看定稿实际解码的 PCM，避免异步回调读到后续来电。末段前须有已确认的语音和至少 420 ms 静音。
    static byte[] measurementTail(byte[] pcm) {
        if (pcm==null || pcm.length%FRAME!=0) return null;
        int frames=pcm.length/FRAME;
        while (frames>0 && level(pcm,(frames-1)*FRAME)<=55) frames--;
        int strong=0, quiet=0, pauseEnd=-1, onset=-1;
        boolean spoken=false;
        for (int i=0;i<frames;i++) {
            int energy=level(pcm,i*FRAME);
            quiet=energy<=55 ? quiet+1 : 0;
            if (spoken && quiet>=21) { pauseEnd=i+1; onset=-1; }
            strong=energy>=115 ? strong+1 : 0;
            if (strong!=3) continue;
            // 允许起声前短暂的弱辅音，随后三帧均达到近端强音门槛。
            if (pauseEnd>=0 && i-2-pauseEnd<=8) onset=i-2;
            pauseEnd=-1;
            spoken=true;
        }
        if (onset<0 || frames-onset<15 || frames-onset>150) return null;
        return Arrays.copyOfRange(pcm,(onset-8)*FRAME,frames*FRAME);
    }

    void validate(long start,long end) {
        if (start<0 || start%20!=0 || end%20!=0 || end<start || end>now ||
                end-start>LIMIT_MS || now-start>frames.length*20L)
            throw new IllegalArgumentException("识别窗口越界");
    }

    byte[] slice(long start,long end,boolean weak,boolean brief) {
        validate(start,end);
        if (start==end) return new byte[0];
        if (!brief) {
            while (end>start && level(frames[index(end-20)],0)<=(weak?12:55)) end-=20;
        } else if (weak && end-start>=100) {
            int floor=Math.min(16,(level(frames[index(start)],0)+level(frames[index(start+20)],0))/2);
            long onset=start;
            while (onset<end && level(frames[index(onset)],0)<=Math.max(10,1.8*floor)) onset+=20;
            if (onset<end) start=Math.max(start,onset-100);
        }
        byte[] result=new byte[(int)(end-start)*32];
        for (long pos=start;pos<end;pos+=20)
            System.arraycopy(frames[index(pos)],0,result,(int)(pos-start)*32,FRAME);
        if (weak) normalize(result,brief);
        return result;
    }

    private static int sample(byte[] pcm,int i) { return (short)((pcm[i]&255)|(pcm[i+1]<<8)); }
    private static int level(byte[] pcm,int offset) {
        int sum=0;
        for (int i=offset;i<offset+FRAME;i+=2) sum+=Math.abs(sample(pcm,i));
        return sum/(FRAME/2);
    }
    // 最后 5 ms 仅供部分识别调度使用，不裁掉样本，也不影响正式句末和接管。
    static int trailingLevel(byte[] frame) {
        int sum=0;
        for (int i=3*FRAME/4;i<FRAME;i+=2) sum+=Math.abs(sample(frame,i));
        return sum/(FRAME/8);
    }
    // 只放大副本，判轮、原音和时钟保持不变。
    private static void normalize(byte[] pcm,boolean brief) {
        int peak=0, audible=0;
        for (int i=0;i<pcm.length;i+=2) peak=Math.max(peak,Math.abs(sample(pcm,i)));
        if (peak<32 || peak>=(brief?1600:197)) return;
        if (!brief) {
            for (int i=0;i<pcm.length;i+=FRAME) if (level(pcm,i)>12) audible++;
            if (audible<5) return;
        }
        int factor=Math.min(24,8000/peak);
        for (int i=0;i<pcm.length;i+=2) {
            int v=sample(pcm,i)*factor;
            pcm[i]=(byte)v;
            pcm[i+1]=(byte)(v>>8);
        }
    }
}
