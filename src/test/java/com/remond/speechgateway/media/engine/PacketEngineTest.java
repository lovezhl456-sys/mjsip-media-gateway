package com.remond.speechgateway.media.engine;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.spi.memory.Frame;

class PacketEngineTest {
    private final AtomicLong clock=new AtomicLong();
    private final PacketEngine engine=new PacketEngine(new NarrowbandCodec(0),20,clock::get);

    private RtpPacket packet(int id) {
        byte[] audio=new byte[160];
        for (int i=0;i<160;i++) audio[i]=(byte)(i%40<20 ? 0x9a : 0x1a);
        return make(id,9,audio);
    }

    private RtpPacket make(int id,long ssrc,byte[] audio) {
        var p=new RtpPacket(false);
        p.wrap(false,0,(65531+id)&65535,(0xfffffe20L+id*160L)&0xffffffffL,ssrc,audio,0,audio.length);
        return p;
    }

    private AudioOrigin next() {
        Frame f=engine.read();
        if (f==null) return null;
        try {
            assertEquals(320,f.getLength());
            assertEquals(20_000_000L,f.getDuration());
            return ((AudioContext)f.getAudioContext()).origin();
        } finally { f.recycle(); }
    }

    @Test void noPreRollAndNoRetroactivePlaybackAfterCutOrRollover() {
        assertFalse(engine.enqueue(packet(0)));
        assertNull(next());
        engine.enqueue(packet(2));
        engine.enqueue(packet(1));
        engine.enqueue(packet(1));
        assertEquals(AudioOrigin.ORIGINAL,next());
        assertFalse(engine.enqueue(packet(0)));
        assertEquals(AudioOrigin.ORIGINAL,next());
        engine.discard();
        assertNull(next());
        assertFalse(engine.enqueue(packet(1)));
        for (int i=3;i<42;i++) {
            clock.set(20_000_000L*i);
            engine.enqueue(packet(i));
            if (i>3) assertEquals(AudioOrigin.ORIGINAL,next());
        }
        assertEquals(1,engine.metrics().get("duplicate"));
        assertEquals(2,engine.metrics().get("late"));
        assertEquals(0,engine.metrics().get("resets"));
    }

    @Test void lossNeverConsumesTheFollowingOriginalAndNeverAmplifiesSilence() {
        for (int i=0;i<=7;i++) {
            clock.set(20_000_000L*i);
            if (i!=4) engine.enqueue(packet(i));
            if (i>0) assertEquals(i==5?AudioOrigin.PLC:AudioOrigin.ORIGINAL,next(),"slot "+i);
        }
        assertEquals(20,engine.metrics().get("plcMs"));
        engine.discard();
        byte[] quiet=new byte[160];
        java.util.Arrays.fill(quiet,(byte)0xff);
        for(int i=20;i<24;i++)engine.enqueue(make(i,9,quiet));
        for(int i=0;i<4;i++)assertEquals(AudioOrigin.ORIGINAL,next());
        for(int i=0;i<3;i++)assertEquals(AudioOrigin.GAP_SILENCE,next());
        assertNull(next());
        assertEquals(60,engine.metrics().get("gapSilenceMs"));
        assertEquals(1,engine.metrics().get("rebuffer"));
    }

    @Test void eventPacketsAndStreamSwitchesDoNotCreateFalseLoss() {
        engine.enqueue(packet(0));
        engine.enqueue(packet(1));
        assertEquals(AudioOrigin.ORIGINAL,next());
        engine.event(packet(2));
        engine.enqueue(packet(6));
        assertEquals(AudioOrigin.ORIGINAL,next());
        assertEquals(AudioOrigin.ORIGINAL,next());
        engine.enqueue(make(0,40,new byte[160]));
        assertFalse(engine.enqueue(packet(7)));
        engine.enqueue(make(1,40,new byte[160]));
        assertEquals(AudioOrigin.ORIGINAL,next());
        assertEquals(1,engine.metrics().get("resets"));
        assertEquals(0,engine.metrics().get("plcMs"));
    }

    @Test void oneTickOfSchedulerPhaseDoesNotSplitCleanSpeechAcrossFrames() {
        for (int i=0; i<100; i++) {
            clock.set(20_000_000L*i);
            engine.enqueue(packet(i));
            if (i>=2) assertEquals(AudioOrigin.ORIGINAL,next());
        }
        assertEquals(0,engine.metrics().get("shrinkMs"));
        assertEquals(0,engine.metrics().get("stretchMs"));
    }

    @Test void arrivalSpreadInsideOneFrameMustNotRetuneAHealthyLocalLine() {
        for(int phase:new int[]{0,5,10,15}) {
            try(var q=new PacketEngine(new NarrowbandCodec(0),20,clock::get)) {
                int id=0;
                for(int i=0;i<151;i++) {
                    int grid=20*i+phase;
                    // 连续四包比常规到包相位晚 17 ms。都在各自截止前，不能把余量再叠加一次。
                    while(id<150) {
                        int arrival=id*20+(id%6>=2?17:0);
                        if(arrival>grid) break;
                        clock.set(arrival*1_000_000L);
                        var frame=packet(id);
                        frame.getBuffer().put(12,(byte)(id+1));
                        q.enqueue(frame);
                        id++;
                    }
                    clock.set(grid*1_000_000L);
                    var frame=q.read();
                    if(i==0) { assertNull(frame); continue; }
                    assertNotNull(frame);
                    try {
                        assertEquals(AudioOrigin.ORIGINAL,((AudioContext)frame.getAudioContext()).origin());
                        assertArrayEquals(com.remond.speechgateway.media.engine.G711.decode(new byte[]{(byte)i},0),
                                java.util.Arrays.copyOfRange(frame.getData(),frame.getOffset(),frame.getOffset()+2));
                    } finally {frame.recycle();}
                }
                assertEquals(150L,q.metrics().get("decoded"));
                assertEquals(20L,q.metrics().get("peakTargetMs"));
                assertEquals(0L,q.metrics().get("stretchMs"));
                assertEquals(0L,q.metrics().get("late"));
            }
        }
    }

    @Test void packetsWithinBudgetDoNotCauseTimeScaling() {
        var events = new ArrayList<int[]>();
        for (int i=0; i<300; i++) events.add(new int[]{i*20+(i%20==10?75:0),i});
        events.sort(Comparator.comparingInt(event -> event[0]));
        try (var q = new PacketEngine(new NarrowbandCodec(0),100,clock::get)) {
            int n=0;
            for (int t=0; t<6100; t+=5) {
                clock.set(t*1_000_000L);
                while (n<events.size() && events.get(n)[0]<=t) q.enqueue(packet(events.get(n++)[1]));
                if (t>=100 && t%20==0) {
                    Frame frame=q.read();
                    assertNotNull(frame);
                    frame.recycle();
                }
            }
            var info=q.metrics();
            assertEquals(300,info.get("decoded"));
            assertEquals(0,info.get("stretchMs"));
            assertEquals(0,info.get("shrinkMs"));
        }
    }

    @Test void recoveryReturnsActualQueueDepthAsWellAsTheTargetAfterAPathStep() {
        int id=0;
        for(int tick=0;tick<800;tick++) {
            clock.set(tick*20_000_000L);
            // 新路径固定增加 80 ms。持续送非静音，不靠停顿或静音消除残留队列。
            if(tick<150 || tick>=154) engine.enqueue(packet(id++));
            var source=next();
            if(tick>=640) {
                assertEquals(AudioOrigin.ORIGINAL,source);
                var m=engine.metrics();
                assertEquals(20L,m.get("targetMs"));
                assertEquals(20L,m.get("depthMs"),"目标已经恢复，实际仍多等了一包");
            }
        }
        var finalMetrics=engine.metrics();
        assertTrue(finalMetrics.get("peakTargetMs")>=80);
        assertTrue(finalMetrics.get("targetReturns")>=1);
        assertEquals(1L,finalMetrics.get("rebuffer"));
        assertEquals(3L,finalMetrics.get("late"));
    }

    @Test void adaptiveQueueGrowsForRepeatedJitterAndShrinksAfterRecovery() {
        record Event(int index,int at) {}
        var events=new ArrayList<Event>();
        for(int i=0;i<800;i++) events.add(new Event(i,i*20+(i<250 && i%10==5?55:0)));
        events.sort(Comparator.comparingInt(Event::at));
        int n=0,emitted=0;
        for(int t=0;t<16000;t+=5) {
            clock.set(t*1_000_000L);
            while(n<events.size() && events.get(n).at<=t)engine.enqueue(packet(events.get(n++).index));
            if(t%20==0 && next()!=null)emitted++;
        }
        var metrics=engine.metrics();
        assertTrue(metrics.get("peakTargetMs")>=60,metrics.toString());
        assertEquals(20,metrics.get("targetMs"));
        assertTrue(metrics.get("stretchMs")>0 && metrics.get("shrinkMs")>0,metrics.toString());
        assertTrue(metrics.get("late")<15,metrics.toString());
        assertEquals(799,emitted);
    }

    @Test void validExtensionAndPaddingAreRemovedAndMalformedInputCannotWakeTheClock() {
        var p=packet(0);
        var b=p.getBuffer();
        b.limit(185);
        b.put(0,(byte)0xb1);
        b.putShort(18,(short)1);
        b.put(24,(byte)33);
        b.put(184,(byte)1);
        var x=Arrival.copy(p,0);
        assertEquals(160,x.data().length);
        assertEquals(33,x.data()[0]);
        b.putShort(18,(short)1000);
        assertFalse(engine.enqueue(p));
        assertEquals(1,engine.metrics().get("invalid"));
        assertNull(next());
    }

    @Test void reportExpiresAndPacketAndSourceProbationAreIndependent() {
        assertEquals(-1,engine.metrics().get("reportAgeMs"));
        engine.report(30);
        assertEquals(117,engine.metrics().get("reportedLossPermille"));
        assertEquals(10,engine.metrics().get("remoteLossPct"));
        clock.set(31_000_000_000L);
        assertEquals(0,engine.metrics().get("remoteLossPct"));
        assertEquals(31000,engine.metrics().get("reportAgeMs"));
        assertEquals(117,engine.metrics().get("reportedLossPermille"));
        engine.close();
        assertFalse(engine.enqueue(packet(1)));
        assertNull(next());
    }
}
