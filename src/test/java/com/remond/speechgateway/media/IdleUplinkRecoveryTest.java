package com.remond.speechgateway.media;

import com.remond.speechgateway.media.engine.G711;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.jitter.FixedJitterBuffer;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.format.AVProfile;

class IdleUplinkRecoveryTest {
    private static byte[] quiet(int type) {
        byte[] data=new byte[160];
        Arrays.fill(data,(byte)(type==8 ? 0xd5 : 0xff));
        return data;
    }

    private static void put(FixedJitterBuffer q,int type,int n,byte[] data,int seqOffset) {
        var packet=new RtpPacket(false);
        packet.wrap(false,type,(65534+n+seqOffset)&65535,(-480L+160*n)&0xffff_ffffL,1234,data,0,data.length);
        q.write(packet,AVProfile.audio.find(type));
    }

    private static void read(FixedJitterBuffer q,int n,byte[] expected) {
        var f=q.read(0);
        assertNotNull(f);
        try {
            assertEquals((65534+n)&65535,f.getSequenceNumber());
            assertArrayEquals(expected,Arrays.copyOfRange(f.getData(),f.getOffset(),f.getOffset()+f.getLength()));
        } finally { f.recycle(); }
    }

    private static FixedJitterBuffer queue(int ms) {
        return new FixedJitterBuffer(new RtpClock(new WallClock()),ms);
    }

    @Test void readsTheActualNextPacketAndKeepsTheConfiguredReorderWindow() {
        for (int type:new int[]{0,8}) {
            var q=queue(20);
            byte[] idle=quiet(type), signed=idle.clone();
            signed[42]^=(byte)128;
            for (int n:new int[]{0,1,3,2}) put(q,type,n,n==1 ? signed : idle,0);
            assertNull(q.pollIdleG711(type));
            read(q,0,idle);
            assertNull(q.pollIdleG711(type==8 ? 0 : 8));
            assertArrayEquals(signed,q.pollIdleG711(type));
            assertNull(q.pollIdleG711(type));
            read(q,2,idle);
            read(q,3,idle);
            assertNull(q.read(0));
            assertEquals(0,q.getDropped());
        }
    }

    @Test void oneNonSilentSampleInAnyAdjacentPacketAlwaysPreservesOriginalDelivery() {
        for (int type:new int[]{0,8}) for (int idx:new int[]{1,2,3}) for (int off:new int[]{0,80,159}) {
            var q=queue(20);
            byte[] idle=quiet(type), low=idle.clone();
            low[off]^=1;
            for (int n=0;n<4;n++) put(q,type,n,n==idx ? low : idle,0);
            read(q,0,idle);
            assertNull(q.pollIdleG711(type));
            for (int n=1;n<4;n++) read(q,n,n==idx ? low : idle);
            assertEquals(0,q.getDropped());
        }
    }

    @Test void gapsOtherDurationsAndLegacyUplinkProtectionDoNotMix() {
        for (int kind=0;kind<6;kind++) {
            var q=queue(kind==1 ? 50 : 20);
            if (kind==2) q.setG711Overflow(i -> fail());
            for (int n=0;n<5;n++) {
                if (kind==0 && n==2) continue;
                put(q,8,n,kind==3 && n==2 ? new byte[80] : quiet(8),kind==4 && n>=2 ? 1 : 0);
            }
            read(q,0,quiet(8));
            if (kind==5) q.setInUse(false);
            assertNull(q.pollIdleG711(8),"kind "+kind);
            read(q,1,quiet(8));
            while(true) {
                var f=q.read(0);
                if (f==null) break;
                f.recycle();
            }
        }
    }

    @Test void noCreditFromShortGapsBackgroundOrExternalControl() {
        var used=new AtomicInteger();
        var open=new AtomicBoolean(true);
        var clock=new IdleUplinkRecovery(open::get,t->{ used.incrementAndGet();return quiet(t); });
        byte[] idle=G711.decode(quiet(8),8);
        long n=0;
        for (;n<200;n++) assertNull(clock.next(new PcmPacket(idle,8000,n*20000000)));
        for (;n<204;n++) assertNull(clock.next(new PcmPacket(idle,8000,n*20000000+50000000)));
        assertNull(clock.next(new PcmPacket(idle,8000,n++*20000000)));
        byte[] faint=idle.clone();
        faint[110]++;
        for (;n<400;n++) assertNull(clock.next(new PcmPacket(faint,8000,n*20000000+60000000)));
        for (int i=0;i<99;i++) assertNull(clock.next(new PcmPacket(idle,8000,n++*20000000+60000000)));
        open.set(false);
        for (int i=0;i<101;i++) assertNull(clock.next(new PcmPacket(idle,8000,n++*20000000+60000000)));
        open.set(true);
        for (int i=0;i<104;i++) assertNull(clock.next(new PcmPacket(idle,8000,n++*20000000+60000000)));
        assertEquals(0,used.get());
    }

    @Test void stableBacklogIsPaidDownOnlyOncePerFrameOwed() {
        for (int type:new int[]{0,8}) {
            var clock=new IdleUplinkRecovery(()->true,IdleUplinkRecoveryTest::quiet);
            byte[] idle=G711.decode(quiet(type),type);
            int received=0;
            for (int j=0;j<325;j++) {
                long ns=20000000L*j+(j<3 ? 0 : 80000000L);
                var extra=clock.next(new PcmPacket(idle,8000,ns,j));
                if (extra!=null) {
                    assertTrue(j>=99);
                    assertArrayEquals(idle,extra.pcm16le());
                    assertEquals(j,extra.mediaCycle());
                    received++;
                }
            }
            assertEquals(3,received);
            assertEquals(received,clock.recovered());
        }
    }
}
