package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.audio.VoiceFusion;

/** 本机低延迟抢占提示。电话侧剔除与近期已送出波形高度一致的回声。 */
final class NearSpeech {
    private final short[][] recent = new short[24][];
    private int index, consecutive;
    private double level,crossings;
    private boolean reflected;
    double level() { return level; }
    double crossings() { return crossings; }
    boolean reflected() { return reflected; }
    private long lastLoud = -2000;
    private int silentFrames,softRun;
    private long strongAt=-2000;
    // 前面有清晰发声，末字却持续偏轻。短促收尾的最后一两帧不代表整个尾字都很弱。
    boolean softEnding() {return softRun>=6 && lastLoud-strongAt<=800;}
    private long risingAt=-1;

    boolean faintOnset(long at) { return risingAt==at; }

    // G.711 解码静音可能为 0 或 ±8。只在连续静音后识别帧尾持续抬升，单个尖峰不算起声。
    private static boolean risingTail(short[] samples,long sum) {
        if (samples.length!=320) return false;
        int tail=16; // 16 kHz 的最后 1 ms
        int energy=0, consecutive=0;
        for (int i=samples.length-tail;i<samples.length;i++) {
            int value=Math.abs((int)samples[i]);
            energy+=value;
            consecutive=value>16 ? consecutive+1 : 0;
        }
        return consecutive>=tail/2 && energy*(samples.length-tail)>=2L*(sum-energy)*tail;
    }

    private static short[] samples(byte[] pcm) {
        short[] v = new short[pcm.length/2];
        for (int i=0; i<v.length; i++) v[i] = (short)((pcm[i*2]&255) | pcm[i*2+1]<<8);
        return v;
    }

    void transmitted(byte[] pcm) { recent[index++ % recent.length] = samples(pcm); }

    boolean voiced(byte[] pcm, long end, boolean playing) {
        return voiced(pcm,end,playing,null);
    }

    boolean voiced(byte[] pcm,long end,boolean playing,VoiceFusion fusion) {
        short[] v = samples(pcm);
        double power = 0;
        long sum = 0;
        int peak=0;
        for (short x : v) {
            int value=Math.abs((int)x);
            power += (double)x*x;
            sum += value;
            peak=Math.max(peak,value);
        }
        level=sum/(double)v.length;
        int changes=0;
        for (int i=1;i<v.length;i++) if ((v[i]<0)!=(v[i-1]<0)) changes++;
        crossings=changes/(double)v.length;
        reflected=playing && level>=10 && echo(v,power);
        if (!playing && silentFrames>=3 && peak>16 && level<=55 && risingTail(v,sum)) risingAt=end;
        silentFrames=peak<=8 ? Math.min(3,silentFrames+1) : 0;
        boolean positive=fusion==null ? sum>=v.length*115:fusion.voiced(level,crossings);
        if (!positive || reflected) {
            consecutive = 0;
            return false;
        }
        if (level>=1650) strongAt=end;
        softRun=level>=760 ? 0 : end-lastLoud>40 ? 1 : softRun+1;
        lastLoud = end;
        consecutive++;
        return true;
    }

    long last() { return lastLoud; }
    boolean sustained() { return consecutive >= 3; }

    private boolean echo(short[] v, double power) {
        for (short[] frame : recent) {
            if (frame == null || frame.length != v.length) continue;
            double cmp=0, dot=0;
            for (int i=0;i<v.length;i+=3) {
                dot += (double)v[i]*frame[i];
                cmp += (double)frame[i]*frame[i];
            }
            if (cmp>0 && power>0 && dot*dot*3 > .82*power*cmp) return true;
        }
        return false;
    }
}
