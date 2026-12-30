package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import com.remond.speechgateway.media.PcmResampler;
import org.junit.jupiter.api.Test;

class TelephoneEchoTest {
    private static byte[] tone(double main,double other) {
        byte[] data=new byte[320];
        for (int i=0;i<160;i++) {
            int s=(int)(main*Math.sin(Math.PI*i/8)+other*Math.sin(Math.PI*i/5));
            data[2*i]=(byte)s;
            data[2*i+1]=(byte)(s>>8);
        }
        return data;
    }

    private static byte[] reference() {
        return PcmResampler.convert(tone(12000,0),8000,24000);
    }

    private static int peak(byte[] data) {
        int peak=0;
        for (int i=0;i<data.length;i+=2)peak=Math.max(peak,Math.abs((short)((data[i]&255)|data[i+1]<<8)));
        return peak;
    }

    @Test void matchesDelayedTelephoneFramesAndExpiresAfterTalkSpurt() {
        var echo=new TelephoneEcho();
        byte[] remote=reference();
        byte[] loop=tone(1800,0);
        assertSame(loop,echo.filter(loop,20));
        echo.sent(remote,60);
        byte[] ref=PcmResampler.convert(remote,24000,8000);
        assertTrue(peak(echo.filter(scaled(ref,.17),140))<5);
        assertTrue(peak(echo.filter(scaled(ref,-.30),540))<5);
        assertSame(ref,echo.filter(ref,360));
        assertSame(loop,echo.filter(loop,680));
        assertSame(loop,new TelephoneEcho().filter(loop,180));
    }

    private static byte[] scaled(byte[] data,double scale) {
        byte[] out=new byte[data.length];
        for(int i=0;i<data.length;i+=2) {
            int value=(int)(scale*(short)((data[i]&255)|data[i+1]<<8));
            out[i]=(byte)value;
            out[i+1]=(byte)(value>>8);
        }
        return out;
    }

    @Test void anIsolatedVowelMatchCannotEraseContinuousNearSpeech() {
        var echo=new TelephoneEcho();
        byte[] incoming=tone(3000,510);
        echo.sent(PcmResampler.convert(tone(0,11000),8000,24000),20);
        assertTrue(incoming==echo.filter(incoming,60));
        echo.sent(reference(),60);
        assertTrue(incoming==echo.filter(incoming,80));
        // 同一路径连续出现就有了延迟证据。混声中的近端仍需保留下来。
        byte[] second=echo.filter(incoming,100);
        assertTrue(peak(second)>380 && peak(second)<peak(incoming)/2);
    }

    @Test void aStrongReturnNeedsNoAdditionalFrameAndIdleGapsCannotPrimeTheFilter() {
        var echo=new TelephoneEcho();
        byte[] remote=reference();
        echo.sent(remote,60);
        echo.filter(tone(0,1800),60);
        echo.filter(tone(0,1800),80);
        echo.filter(tone(0,1800),100);
        assertTrue(peak(echo.filter(scaled(PcmResampler.convert(remote,24000,8000),.2),120))<5);
        byte[] mixed=tone(3000,540);
        assertTrue(peak(echo.filter(mixed,460))<peak(mixed)/2);
    }

    @Test void aGapDuringConversationDoesNotForgetAnObservedEchoPath() {
        var echo=new TelephoneEcho();
        byte[] remote=reference();
        echo.sent(remote,60);
        assertTrue(peak(echo.filter(scaled(PcmResampler.convert(remote,24000,8000),.16),120))<5);
        for(int i=0;i<4;i++)echo.filter(tone(0,1800),440+i*20);
        byte[] mixed=tone(3000,540);
        assertTrue(peak(echo.filter(mixed,520))<peak(mixed)/2);
    }

    @Test void aShortMatchAtTheStartCannotHideTheOnsetOfEcho() {
        var echo=new TelephoneEcho();
        byte[] local=tone(3000,510);
        echo.sent(PcmResampler.convert(tone(0,11000),8000,24000),20);
        echo.filter(local,60);
        byte[] other=tone(0,3000);
        byte[] mixed=local.clone();
        System.arraycopy(other,160,mixed,160,160);
        byte[] out=tone(12000,0);
        System.arraycopy(tone(0,12000),160,out,160,160);
        echo.sent(PcmResampler.convert(out,8000,24000),60);
        assertTrue(peak(echo.filter(mixed,80))<peak(mixed)/2);
    }

    @Test void leavesDistinctNearSpeechAndPreservesMixedResidual() {
        var echo=new TelephoneEcho();
        byte[] remote=reference();
        echo.sent(remote,20);
        byte[] local=tone(0,1800);
        assertSame(local,echo.filter(local,160));
        byte[] both=tone(2000,2200);
        assertSame(both,echo.filter(both,180));
        byte[] mix=scaled(PcmResampler.convert(remote,24000,8000),.25);
        byte[] low=tone(0,410);
        for(int i=0;i<mix.length;i+=2) {
            int s=(short)((mix[i]&255)|mix[i+1]<<8)+(short)((low[i]&255)|low[i+1]<<8);
            mix[i]=(byte)s;
            mix[i+1]=(byte)(s>>8);
        }
        byte[] result=echo.filter(mix,200);
        assertTrue(peak(result)>300 && peak(result)<500);
        assertTrue(peak(mix)>2000);
    }
}
