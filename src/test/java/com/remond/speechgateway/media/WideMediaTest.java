package com.remond.speechgateway.media;

import static org.junit.jupiter.api.Assertions.*;
import com.remond.speechgateway.config.RecordingProperties;
import com.remond.speechgateway.media.engine.AudioContext;
import com.remond.speechgateway.media.engine.AudioOrigin;
import com.remond.voice.trace.VoiceTrace;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WideMediaTest {
    private static byte[] tone(int n,int hz) {
        var b=ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<320;i++) {
            double t=(n*320+i)/16000.;
            b.putShort((short)((9000+3000*Math.sin(t*23))*Math.sin(Math.TAU*hz*t)));
        }
        return b.array();
    }
    private static PcmPacket frame(byte[] wide,long at,AudioOrigin kind) {
        return new PcmPacket(new byte[320],8000,at,at/20_000_000L,new AudioContext(kind,wide));
    }
    private static double band(byte[] bytes,int start,int stride,int hz) {
        ByteBuffer b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        double sin=0,cos=0;
        for(int i=0;start+i*stride+1<bytes.length;i++){
            double angle=Math.TAU*hz*i/16000;
            int v=b.getShort(start+i*stride);
            sin+=v*Math.sin(angle);
            cos+=v*Math.cos(angle);
        }
        return Math.hypot(sin,cos);
    }

    @Test @Tag("media-engine")
    void noiseReductionUsesTheWideSignalAndKeepsProvenance() {
        var ns=new UplinkDenoiser(true);
        try {
            int high=0;
            for(int n=0;n<80;n++) {
                var wide=tone(n,5100);
                var in=frame(wide,n*20_000_000L,n==12?AudioOrigin.PLC:AudioOrigin.ORIGINAL);
                var out=ns.apply(in,true,null);
                assertNotSame(in,out);
                assertEquals(n!=12,out.original());
                assertArrayEquals(wide,in.wide16());
                assertEquals(640,out.wide16().length);
                assertEquals(320,out.pcm16le().length);
                if(band(out.wide16(),0,2,5100)>20000) high++;
            }
            assertTrue(high>=20,"应保留高于 4kHz 的有效样本 "+high);
            var silent=new PcmPacket(new byte[320],8000,1_600_000_000L);
            assertNull(ns.apply(silent,true,null).wide16());
            var counters=new java.util.HashMap<String,Long>();
            ns.metrics(counters);
            assertEquals(80,counters.get("nsWide"));
            assertEquals(0,counters.get("nsFallback"));
        } finally {ns.close(VoiceTrace.NOOP);}
    }

    @Test void selectedProbeWritesAlignedWideTracksAlongsideLegacyFile(@TempDir Path root) throws Exception {
        String id="probe-"+"f".repeat(32);
        assertNull(CallRecording.prepare(new RecordingProperties(root,Set.of()),id));
        var prepare=CallRecording.prepare(new RecordingProperties(root,Set.of(id)),id);
        CallRecording rec;
        try(prepare) {rec=prepare.start(ignored->{},16000);}
        try(rec) {
            rec.received(frame(tone(0,4600),System.nanoTime(),AudioOrigin.ORIGINAL));
            rec.sentPcm(new byte[320],tone(0,5100));
            rec.sentPcm(new byte[320],null);
        }
        assertTrue(rec.finished().get(2,TimeUnit.SECONDS));
        byte[] legacy=Files.readAllBytes(root.resolve(id+"/call.wav"));
        byte[] wide=Files.readAllBytes(root.resolve(id+"/call-16k.wav"));
        assertEquals((legacy.length-44)*2,wide.length-44);
        assertEquals(16000,ByteBuffer.wrap(wide).order(ByteOrder.LITTLE_ENDIAN).getInt(24));
        assertEquals(8000,ByteBuffer.wrap(legacy).order(ByteOrder.LITTLE_ENDIAN).getInt(24));
        assertTrue(band(wide,44,4,4600)>500000);
        assertTrue(band(wide,46,4,5100)>500000);
        assertFalse(Files.exists(root.resolve(id+"/left16.pcm")));
        assertTrue(Files.readString(root.resolve(id+"/status.json")).contains("\"wide_tx_frames\":1"));
    }
}
