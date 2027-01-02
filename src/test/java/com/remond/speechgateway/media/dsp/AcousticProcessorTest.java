package com.remond.speechgateway.media.dsp;

import static org.junit.jupiter.api.Assertions.*;

import com.remond.speechgateway.provider.atd.audio.WebRtcVad;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("media-engine")
class AcousticProcessorTest {
    @Test void zeroLimitKeepsVoiceProbabilityAndReferenceWithoutChangingRecognitionSamples() {
        try(var processor=new AcousticProcessor(AcousticProcessor.Mode.BALANCED,0)) {
            assertTrue(processor.ready());
            byte[] input=new byte[640];
            for(int i=0;i<6;i++) assertSame(input,processor.speech(input,true,false));
            assertEquals(0L,processor.metrics().get("agcMaxDb"));
            assertTrue(processor.metrics().get("tinyBlocks")>0);
        }
        assertThrows(IllegalArgumentException.class,()->new AcousticProcessor(AcousticProcessor.Mode.BALANCED,13));
    }

    @Test void monitorIsBitExactAndReportsBothSilenceAndTone() {
        assertTrue(NativeMedia.available());
        try (var monitor=new AcousticProcessor(AcousticProcessor.Mode.MONITOR);
             var fvad=new WebRtcVad("")) {
            assertTrue(monitor.ready());
            byte[] tone=new byte[640];
            var buf=ByteBuffer.wrap(tone).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<320;i++) buf.putShort((short)(3500*Math.sin(i*Math.TAU/16)));
            byte[] prior=tone.clone();
            for(int i=0;i<100;i++) {
                assertSame(tone,monitor.speech(tone,true,false));
                assertEquals(0,fvad.process(new byte[320]));
            }
            assertArrayEquals(prior,tone);
            var metrics=monitor.metrics();
            assertEquals(62,metrics.get("tinyBlocks"));
            assertEquals(0,metrics.get("tinySpeech"));
            assertEquals(0,metrics.get("fallback"));
        }
    }

    @Test void doesNotUseSyntheticOrReflectedPcmToStartNewSpeech() {
        var front=new AcousticProcessor(AcousticProcessor.Mode.BALANCED);
        try (front) {
            assertTrue(front.ready());
            byte[] loud=new byte[640];
            for(int i=1;i<640;i+=2)loud[i]=127;
            for(int i=0;i<100;i++) {
                assertSame(loud,front.speech(loud,false,false));
                assertSame(loud,front.speech(loud,true,true));
            }
            assertEquals(0,front.metrics().get("tinyBlocks"));
            assertEquals(100,front.metrics().get("synthetic"));
            assertSame(loud,front.echo(loud,loud,0,false));
            assertEquals(2,front.speech(new byte[2],true,false).length);
            assertNotSame(loud,front.speech(loud,true,false));
        }
        front.close();
        assertFalse(front.ready());
    }

    @Test void adaptiveEchoLearnsADelayedPathButRejectsOverlappingNearVoice() {
        var rng=new Random(17);
        byte[][] played=new byte[300][320];
        for(var frame:played) {
            var buffer=ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<160;i++) buffer.putShort((short)rng.nextInt(-13000,13000));
        }
        try(var front=new AcousticProcessor(AcousticProcessor.Mode.BALANCED)) {
            assertTrue(front.ready());
            int removed=0,kept=0;
            for(int i=0;i<played.length;i++) {
                front.sent(played[i],i*20L);
                byte[] mic=new byte[320];
                var echo=ByteBuffer.wrap(played[Math.max(0,i-3)]).order(ByteOrder.LITTLE_ENDIAN);
                var mix=ByteBuffer.wrap(mic).order(ByteOrder.LITTLE_ENDIAN);
                for(int k=0;k<160;k++) {
                    int voice=i>=260?(int)(8000*Math.sin(k*Math.TAU*7/160)):0;
                    mix.putShort((short)(echo.getShort()/4+voice));
                }
                byte[] result=front.echo(mic,mic,i*20L+20,true);
                if(i>=120 && i<260 && result!=mic) removed++;
                if(i>=260 && result==mic) kept++;
            }
            assertTrue(removed>30, "稳定回声获得滤波的帧数 "+removed);
            assertEquals(40,kept);
        }
    }
}
