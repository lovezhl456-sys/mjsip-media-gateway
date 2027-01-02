package com.remond.speechgateway.media.engine;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpPacket;
import static org.junit.jupiter.api.Assertions.*;

class PlayoutClockTest {
    @Test void ignoresPathStepsAndTracksOpposingSlopesWithoutChangingTheNumberOfClocks() {
        for(int rate:new int[]{-500,500}) {
            var clock=new PlayoutClock();
            for(int i=0;i<=600;i++)
                clock.sample(i*20L,i*20_000_000L+i*20L*rate);
            assertEquals(rate,clock.ppm());
            int change=0;
            for(int i=0;i<1000;i++) change+=clock.adjust(true);
            assertEquals(rate>0?14:-10,change);
            for(int i=601;i<1500;i++)
                clock.sample(i*20L,i*20_000_000L+80_000_000);
            assertEquals(0,clock.ppm());
            clock.reset();
            assertEquals(0,clock.adjust(true));
        }
    }

    @Test void sparseSpikesDoNotPermanentlyMoveTheFloor() {
        var target=new DelayTarget(20);
        for(int i=0;i<600;i++) {
            target.sample(i*20L,i*20_000_000L+(i%86==44?95_000_000L:0));
        }
        assertEquals(20,target.ms());
        target.reserveFollowing();
        assertEquals(40,target.ms());
        for(int i=600;i<830;i++) target.sample(i*20L,i*20_000_000L);
        assertEquals(0,target.reservationMs());
        assertEquals(20,target.ms());
        assertTrue(target.returns()>0);
    }

    @Test void recoveryDurationUsesMonotonicTimeEvenWhenPacketSizeChanges() {
        for(int duration:new int[]{10,20,30,40}) {
            var target=new DelayTarget(20);
            target.sample(0,0);
            target.reserveFollowing();
            int packets=0;
            while(target.returns()==0 && packets<500) {
                packets++;
                target.sample((long)packets*duration,packets*duration*1_000_000L);
            }
            assertEquals(1,target.returns());
            assertEquals((long)packets*duration,target.lastReturnMs());
        }
    }

    private static class Source implements PacketCodec {
        private final boolean redundant;
        private long restored;
        Source(boolean redundant) {this.redundant=redundant;}
        public int type(){return 115;}
        public String name(){return "OPUS";}
        public int clockRate(){return 48000;}
        public int pcmRate(){return 16000;}
        public void resetDecoder(){}
        public boolean valid(byte[] bytes){return bytes.length==2;}
        public boolean hasFec(){return true;}
        public boolean redundant(byte[] bytes){return redundant;}
        public long recovered(){return restored;}
        public short[] decode(byte[] bytes){
            var voice=new short[320];
            java.util.Arrays.fill(voice,(short)3000);
            return voice;
        }
        public short[] conceal(byte[] bytes){
            if(bytes!=null && redundant) restored++;
            return decode(bytes);
        }
    }
    private static void enqueue(PacketEngine engine,int id) {
        RtpPacket p=new RtpPacket(false);
        p.wrap(false,115,id,id*960L,321,new byte[]{1,2},0,2);
        engine.enqueue(p);
    }
    private Map<String,Long> delayedNext(boolean fec,boolean adaptive) {
        long[] now={0};
        try(var e=new PacketEngine(new Source(fec),20,()->now[0],adaptive)){
            for(int i=0;i<280;i++){
                now[0]=i*20_000_000L;
                int slot=i%10;
                if(i<20 || slot>1) enqueue(e,i);
                // 同一时刻先到达下一周期的包，迟到的冗余包仍然需要统计。
                if(i>=20 && slot==2) enqueue(e,i-1);
                var f=e.read();
                if(i>0) assertNotNull(f);
                if(f!=null) f.recycle();
            }
            return e.metrics();
        }
    }
    @Test void onlyActualLateRedundancyCanJustifyAnotherTwentyMs() {
        var fixed=delayedNext(true,false);
        assertEquals(0,fixed.get("fecDecodedMs"));
        assertEquals(0,fixed.get("fecReserveEvents"));
        var enabled=delayedNext(true,true);
        assertTrue(enabled.get("fecDecodedMs")>=360,enabled.toString());
        assertEquals(1,enabled.get("fecReserveEvents"));
        assertTrue(enabled.get("fecLateRedundant")>=2);
        assertEquals(20000L,enabled.get("fecLateMaxUs"));
        assertEquals(20000L,enabled.get("fecLateAvgUs"));
        assertTrue(enabled.containsKey("fecLeadAvgUs"));
        assertEquals(0,enabled.get("late"));
        var disabled=delayedNext(false,true);
        assertEquals(0,disabled.get("fecReserveEvents"));
        assertEquals(0,disabled.get("fecDecodedMs"));
    }
}
