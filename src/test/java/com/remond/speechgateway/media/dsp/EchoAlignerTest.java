package com.remond.speechgateway.media.dsp;

import java.util.HashMap;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EchoAlignerTest {
    private static final int FRAME=160;
    private static short[] far() {
        var rng=new Random(702);
        var wave=new short[400*FRAME];
        for(int i=0;i<wave.length;i++) wave[i]=(short)rng.nextInt(-10000,10001);
        return wave;
    }
    private static long energy(short[] wave) {
        long e=0;
        for (short x:wave) e+=(long)x*x;
        return e;
    }
    private static int sample(short[] sent,int i) {return i<0?0:sent[i];}
    private static int sample(byte[] pcm,int i) {return (short)((pcm[2*i]&255)|pcm[2*i+1]<<8);}

    @Test void handlesNonAlignedDelaysAndNeverLearnsAnUnrelatedNearSpeaker() {
        var x=far();
        for(int lag:new int[]{0,1,536,1928,1976,4799,4800}) {
            var a=new EchoAligner();
            var rng=new Random(23);
            int clean=0;
            for(int i=0;i<240;i++) {
                short[] frame=new short[FRAME],in=new short[FRAME];
                System.arraycopy(x,i*FRAME,frame,0,FRAME);
                a.reference(frame,i*20L);
                for(int k=0;k<FRAME;k++) in[k]=(short)(i>=160?rng.nextInt(-5000,5001):sample(x,i*FRAME+k-lag)/4);
                var y=a.subtract(in,energy(in),i*20L+20,false);
                if(i>=160) assertNull(y,"不能遮掉独立近端");
                else if(i>=70 && y!=null) {
                    for(int k=0;k<FRAME;k++) assertTrue(Math.abs(sample(y,k))<5);
                    clean++;
                }
            }
            assertTrue(clean>85,"未能按样本对齐 "+lag+" "+clean);
        }
    }

    @Test void keepsWeakSpeechAcrossTwoDelayedCopiesAndTracksSlippage() {
        for(boolean drift:new boolean[]{false,true}) {
            var a=new EchoAligner();
            var x=far();
            double ref=0,remain=0,local=0,cross=0;
            for(int i=0;i<400;i++) {
                short[] frame=new short[FRAME],in=new short[FRAME];
                System.arraycopy(x,i*FRAME,frame,0,FRAME);
                a.reference(frame,i*20L);
                int[] other=new int[FRAME];
                for(int k=0;k<FRAME;k++) {
                    int p=i*FRAME+k-1928-(drift?i*FRAME/2000:0);
                    if(i>=300) other[k]=(int)(630*Math.cos(Math.TAU*7*k/FRAME));
                    in[k]=(short)(other[k]+sample(x,p)/4+(drift?0:sample(x,p-296)/7));
                }
                byte[] y=a.subtract(in,energy(in),i*20L+20,false);
                if(i<100) continue;
                for(int k=0;k<FRAME;k++){
                    int v=y==null?in[k]:sample(y,k);
                    if(i<300){ref+=(long)in[k]*in[k];remain+=(long)v*v;}
                    else {local+=other[k]*other[k];cross+=other[k]*v;}
                }
            }
            var data=new HashMap<String,Long>();
            a.snapshot(data);
            assertTrue(remain<ref*.02,data.toString());
            assertEquals(1,cross/local,.08);
            assertTrue(data.get("echoProtected")>75);
            if(drift) assertTrue(data.get("echoTrackedChanges")>12,data.toString());
            else assertTrue(data.get("echoSecondary")>150,data.toString());
        }
    }

    @Test void sendReceiptsMayStraddleInputFramesWithoutBecomingDelayDrift() {
        var a=new EchoAligner();
        var signal=far();
        short[] delayed=null;
        int matched=0;
        for(int i=0;i<212;i++) {
            long now=i*20L;
            if(delayed!=null) {
                a.reference(delayed,now,(now-20)*1_000_000L);
                delayed=null;
            }
            if(i<200) {
                var frame=java.util.Arrays.copyOfRange(signal,i*FRAME,(i+1)*FRAME);
                if(i%4==0) delayed=frame;
                else a.reference(frame,now,now*1_000_000L);
            }
            var in=new short[FRAME];
            for(int k=0;k<FRAME;k++) in[k]=(short)(sample(signal,i*FRAME+k-1928)/4);
            var out=a.subtract(in,energy(in),now+20,false);
            if(i>=60 && out!=null) {
                for(int k=0;k<FRAME;k++) assertTrue(Math.abs(sample(out,k))<5);
                matched++;
            }
        }
        var data=new HashMap<String,Long>();
        a.snapshot(data);
        assertEquals(152,matched,"含最后一帧发出后 12 帧的回声");
        assertEquals(1928L,data.get("echoDelaySamples"));
        assertEquals(0L,data.get("echoDriftSamples"));
    }

    @Test void actualTransmissionBreakInvalidatesHistoryEvenWhenInputHadNoGap() {
        var a=new EchoAligner();
        var signal=far();
        for(int i=0;i<40;i++)
            a.reference(java.util.Arrays.copyOfRange(signal,i*FRAME,(i+1)*FRAME),i*20L,i*20_000_000L);
        var in=new short[FRAME];
        for(int k=0;k<FRAME;k++) in[k]=(short)(signal[40*FRAME+k-1928]/4);
        a.reference(new short[FRAME],800,840_000_000L);
        assertNull(a.subtract(in,energy(in),820,false));
    }

    @Test void expiresOldReferencesAndRestartsAfterDiscontinuity() {
        var a=new EchoAligner();
        var x=far();
        short[] input=new short[FRAME];
        for(int i=0;i<4;i++) {
            short[] f=new short[FRAME];
            System.arraycopy(x,i*FRAME,f,0,FRAME);
            a.reference(f,i*20L);
            for(int k=0;k<FRAME;k++) input[k]=(short)(f[k]/4);
            a.subtract(input,energy(input),i*20L+20,false);
        }
        assertNull(a.subtract(input,energy(input),681,false));
        a.reference(new short[FRAME],740);
        assertNull(a.subtract(input,energy(input),760,false));
        assertNull(a.subtract(input,energy(input),500,false));
    }
}
