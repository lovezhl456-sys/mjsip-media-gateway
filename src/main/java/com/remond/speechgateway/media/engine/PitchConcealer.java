package com.remond.speechgateway.media.engine;

import java.util.Arrays;

/** G.711 短缺口按历史波形估计。音高不可靠时只让帧尾快速衰减，避免把底噪变成周期音。 */
final class PitchConcealer {
    private static final int STEP = 160;
    private final short[] history = new short[STEP * 2];
    private int good, missing, lag, fade;

    void reset() {
        Arrays.fill(history, (short)0);
        good = missing = lag = fade = 0;
    }

    short[] good(short[] frame) {
        if (missing > 0) {
            int overlap=Math.min(40, 16+missing/24);
            for (int i=0;i<overlap;i++)
                frame[i]=Pcm.mix(extrapolate(missing+i),frame[i],i+1,overlap);
            missing=0;
            good=0;
        }
        System.arraycopy(history,STEP,history,0,STEP);
        System.arraycopy(frame,0,history,STEP,STEP);
        good=Math.min(2,good+1);
        return frame;
    }

    short[] replace() {
        if (missing==0) estimate();
        short[] out=new short[STEP];
        for (int i=0;i<STEP;i++) out[i]=extrapolate(missing+i);
        missing=Math.min(480,missing+STEP);
        return out;
    }

    private short extrapolate(int n) {
        if (lag==0 || n>=fade) return 0;
        short sample=history[history.length-lag+n%lag];
        int ramp=fade==480 ? 80:0;
        return n<ramp ? sample : (short)(sample*(fade-n)/(fade-ramp));
    }

    private void estimate() {
        lag=fade=0;
        if (good==0) return;
        int n=good==1 ? 64:144, end=history.length;
        double power=0;
        for (int i=end-n;i<end;i++) power+=(double)history[i]*history[i];
        if (power<=n*16*16) return;
        double best=0;
        for (int period=20; period<=Math.min(128,good*STEP-n);period++) {
            double cross=0,previous=0;
            for (int i=end-n;i<end;i++) {
                double delayed=history[i-period];
                cross+=history[i]*delayed;
                previous+=delayed*delayed;
            }
            double corr=cross/Math.sqrt(power*previous+1);
            if (corr>best+.001) {
                best=corr;
                lag=period;
            }
        }
        if (best<.55) {
            lag=40;
            fade=64;
        } else fade=480;
    }
}
