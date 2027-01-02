package com.remond.speechgateway.media.dsp;

import static org.junit.jupiter.api.Assertions.*;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.engine.AudioContext;
import com.remond.speechgateway.media.engine.AudioOrigin;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;

@Tag("media-engine")
class NativeCodecTest {
    private static Frame frame(int index,int hz) {
        var f=Memory.allocate(320);
        f.setOffset(0);
        f.setLength(320);
        f.setPlaybackGeneration(1);
        var data=ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN);
        for (int i=0;i<320;i++) {
            double t=(index*320+i)/16000.0;
            short value=(short)(11000*Math.sin(Math.TAU*hz*t+1.6*Math.sin(17*t)));
            data.putShort(value);
            if (i%2==0) {
                f.getData()[i]=(byte)value;
                f.getData()[i+1]=(byte)(value>>8);
            }
        }
        f.setAudioContext(new AudioContext(AudioOrigin.ORIGINAL,data.array()));
        return f;
    }

    @Test void actualCodecsKeepTheClockAndRecoverAfterLossAndReset() {
        for(Codec codec:new Codec[]{Codec.OPUS,Codec.G722,Codec.G729}) {
            var profile=CodecProfile.of(codec,codec==Codec.OPUS?117:codec.payloadType(),"useinbandfec=1");
            var tx=new NativeCodec(profile);
            try(tx;var rx=new NativeCodec(profile)) {
                long energy=0;
                for(int i=0;i<40;i++) {
                    var f=frame(i,codec==Codec.G729?430:5100);
                    try {
                        if(i>=20) f.setPlaybackGeneration(2);
                        var wire=tx.encode(f,10);
                        assertNotNull(wire,codec.name());
                        assertTrue(rx.valid(wire));
                        var pcm=i==14?rx.conceal(null):rx.decode(wire);
                        assertNotNull(pcm,codec.name());
                        assertEquals(codec.pcmRate()/50,pcm.length);
                        for(short sample:pcm) energy+=(long)sample*sample;
                        if(i==19)rx.resetDecoder();
                    } finally {f.recycle();}
                }
                assertTrue(energy>1e9,"编码后无声 "+codec);
                assertNull(rx.decode(new byte[0]));
            }
            tx.close();
            assertNull(tx.conceal(null));
        }
    }

    @Test void opusCountsOnlyActualLbrrAndNeverAssumesAllNextPacketsContainFec() {
        for(boolean fec:new boolean[]{false,true}) {
            var profile=CodecProfile.of(Codec.OPUS,115,"useinbandfec="+(fec?1:0)+";maxaveragebitrate=24000");
            try(var tx=new NativeCodec(profile);var rx=new NativeCodec(profile)) {
                for(int i=0;i<90;i++) {
                    var f=frame(i,170);
                    try {
                        var packet=tx.encode(f,20);
                        if (i%4==0 && i>0) assertEquals(320,rx.conceal(packet).length);
                        if (i%4!=3) assertEquals(320,rx.decode(packet).length);
                    } finally {f.recycle();}
                }
                if (fec) assertTrue(rx.recovered()>0);
                else assertEquals(0,rx.recovered());
            }
        }
    }
}
