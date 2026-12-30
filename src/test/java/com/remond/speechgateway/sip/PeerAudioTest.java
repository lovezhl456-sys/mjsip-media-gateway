package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class PeerAudioTest {
    @Test void nextDeadlineRoundsUpAndNeverBlocksAfterExpiry() {
        var clock=new PeerAudio.InputClock(0);
        assertEquals(60,clock.waitMillis(0));
        assertEquals(1,clock.waitMillis(59_999_999L));
        assertEquals(0,clock.waitMillis(60_000_000L));
        assertTrue(clock.needsSilence(70_000_000L));
        assertEquals(10,clock.waitMillis(70_000_000L));
    }

    @Test void downlinkAcceptsOneCopyAcrossRolloverAndDiscardsOlderFrames() throws Exception {
        var samples = new java.util.concurrent.LinkedBlockingQueue<Long>();
        var observer = new com.remond.speechgateway.provider.SpeechBackend.Output() {
            public void play(long gen,byte[] pcm,int rate) { samples.offer(gen); }
            public long interrupt(String why) { return 2; }
            public void transcript(long gen,String msg) {}
        };
        var gen = new AtomicLong(1);
        try (var target = new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
             var media=new PeerAudio(observer,gen)) {
            media.start(target.getLocalPort(),false,false);
            media.offer(1,new byte[320]);
            target.setSoTimeout(2000);
            target.receive(new DatagramPacket(new byte[172],172));
            for (int seq : new int[]{65534,65534,65535,0,65535,0,1}) {
                var packet=ByteBuffer.allocate(172);
                packet.putShort((short)0x8000).putShort((short)seq).putInt(160*seq).putInt(8);
                target.send(new DatagramPacket(packet.array(),172,new InetSocketAddress("127.0.0.1",media.port())));
            }
            for (int i=0; i<4; i++) assertEquals(1L,samples.poll(2,java.util.concurrent.TimeUnit.SECONDS));
            assertNull(samples.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS));
            assertTrue(media.healthy());
        }
    }

    @Test void silenceOnlyAfterTwoMissingFramesAndNoBurstAfterPause() {
        long ms = 1_000_000;
        var clock = new PeerAudio.InputClock(0);
        for (int i=1; i<100; i++) {
            long now = i*20*ms;
            assertFalse(clock.needsSilence(now));
            clock.received(now);
        }
        assertFalse(clock.needsSilence(2039*ms));
        assertTrue(clock.needsSilence(2040*ms));
        assertFalse(clock.needsSilence(2059*ms));
        assertTrue(clock.needsSilence(2064*ms));
        assertTrue(clock.needsSilence(2080*ms));
        assertTrue(clock.needsSilence(5000*ms));
        assertFalse(clock.needsSilence(5000*ms));
        clock.received(5010*ms);
        assertFalse(clock.needsSilence(5069*ms));
        assertTrue(clock.needsSilence(5070*ms));
    }

    @Test void onlyOptedInLegKeepsPcmuClockAndResumesRealAudio() throws Exception {
        for (boolean fill : new boolean[]{false,true}) {
            var generation = new AtomicLong(1);
            try (var peer = new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
                 var media = new PeerAudio(null,generation)) {
                peer.setSoTimeout(fill ? 1500 : 220);
                media.start(peer.getLocalPort(),false,fill);
                var packet = new DatagramPacket(new byte[256],256);
                if (!fill) {
                    assertThrows(SocketTimeoutException.class,()->peer.receive(packet));
                    continue;
                }
                int prevSeq=0,prevTime=0;
                var buf=ByteBuffer.wrap(packet.getData());
                for (int i=0; i<5; i++) {
                    if (i==2) generation.incrementAndGet();
                    peer.receive(packet);
                    assertEquals(172,packet.getLength());
                    assertEquals(0,buf.get(1)&127);
                    if (i>0) {
                        assertEquals((prevSeq+1)&65535,Short.toUnsignedInt(buf.getShort(2)));
                        assertEquals(prevTime+160,buf.getInt(4));
                    }
                    prevSeq=Short.toUnsignedInt(buf.getShort(2));
                    prevTime=buf.getInt(4);
                    for (int j=12; j<172;j++) assertEquals(127,buf.get(j)&127);
                }
                var voice=new byte[320];
                java.util.Arrays.fill(voice,(byte)12);
                media.offer(2,voice);
                for(int i=0;i<8;i++) {
                    peer.receive(packet);
                    if ((buf.get(12)&127)!=127) break;
                }
                assertNotEquals(127,buf.get(12)&127);
            }
        }
    }

    @Test void connectionSilenceNeverAccumulatesButQuietGreetingAndPausesSurvive() throws Exception {
        var greeting = new PeerAudio.Greeting();
        var silence = new byte[320];
        var quiet = new byte[320];
        quiet[319] = 1;
        for (int i = 0; i < 300; i++) greeting.hold(silence);
        assertFalse(greeting.pending());
        greeting.hold(quiet);
        greeting.hold(silence);
        greeting.hold(quiet);
        assertSame(quiet, greeting.take());
        assertSame(silence, greeting.take());
        assertSame(quiet, greeting.take());
        assertFalse(greeting.pending());
    }

    @Test void realGreetingIsBoundedAndCancelledGenerationIsDiscarded() throws Exception {
        var greeting = new PeerAudio.Greeting();
        var voice = new byte[320];
        voice[0] = 8;
        for (int i = 0; i < 150; i++) greeting.hold(voice);
        assertThrows(IOException.class, () -> greeting.hold(new byte[320]));
        greeting.clear();
        greeting.hold(new byte[320]);
        assertFalse(greeting.pending());
    }
}
