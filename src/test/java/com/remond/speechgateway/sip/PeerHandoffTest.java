package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerHandoffTest {
    private static final String ID = "probe-1234567890abcdef1234567890abcdef";
    private static final String TICKET = "8ea609dac9ff40369544b3fa30859abd";

    @Test void refusesBadIdsAndSecondOwner(@TempDir Path root) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new PeerHandoff(root,ID,"9927","../other"));
        assertThrows(IllegalArgumentException.class, () -> new PeerHandoff(root,"bad","9927","p-"+TICKET));
        assertThrows(IllegalArgumentException.class, () -> new PeerHandoff(root,ID,"/123","s-"+TICKET));
        var original = new PeerHandoff(root,ID,"9927","p-"+TICKET);
        var backup = new PeerHandoff(root,ID,"9927","s-"+TICKET);
        original.reserve();
        assertThrows(IOException.class, backup::reserve);
        assertThrows(IOException.class, backup::read);
        backup.release();
        assertTrue(Files.exists(root.resolve(ID+"-"+TICKET)));
        original.release();
        assertFalse(Files.exists(root.resolve(ID+"-"+TICKET)));
    }

    @Test void dialogIdAndByeAreReusedWithoutCallingInvite() throws Exception {
        try (var socket = new DatagramSocket(new InetSocketAddress("127.0.0.1",0))) {
            var original = new LoopbackDialog(socket,"9924",15972);
            original.remoteTag = "r1";
            var state = new PeerHandoff.Binding(1,1,socket.getLocalPort(),49002,49004,true,
                    original.call,original.branch,"r1",3,0);
            var resumed = new LoopbackDialog(socket,"9924",15972,state);
            assertEquals(original.request("BYE","-bye",""),resumed.request("BYE","-bye",""));
            assertEquals(original.request("ACK","-ack",""),resumed.request("ACK","-ack",""));
        }
    }

    @Test void sameJvmCannotClaimAndDifferentRouteCannotRead(@TempDir Path root) throws Exception {
        var writer = new PeerHandoff(root,ID,"9921","p-"+TICKET);
        var area = root.resolve(ID+"-"+TICKET);
        var reader = new PeerHandoff(root,ID,"9921","s-"+TICKET);
        writer.reserve();
        try (var sip=new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
             var media=new PeerAudio(null, new AtomicLong(1))) {
            var dialog = new LoopbackDialog(sip,"9921",15972);
            dialog.remoteTag = "ok";
            writer.publish(dialog,media,49022,true,1);
            assertEquals(8, Files.size(area.resolve("clock")));
            assertThrows(IOException.class,reader::read);
            assertThrows(IOException.class,() -> new PeerHandoff(root,ID,"9927","s-"+TICKET).read());
            assertFalse(Files.readString(area.resolve("dialog")).contains("a=fingerprint"));
        } finally {
            writer.release();
        }
        assertFalse(Files.exists(area));
    }

    @Test void standbyIgnoresDelayedCopyAcrossWrapAndNextTakeover(@TempDir Path root) throws Exception {
        var active = new PeerHandoff(root,ID,"9989","p-"+TICKET);
        active.reserve();
        var file = root.resolve(ID+"-"+TICKET).resolve("clock");
        var heard = new java.util.concurrent.LinkedBlockingQueue<Integer>();
        var out = new com.remond.speechgateway.provider.SpeechBackend.Output() {
            public void play(long gen,byte[] pcm,int rate) { heard.offer(rate); }
            public long interrupt(String why) { return 2; }
            public void transcript(long gen,String msg) {}
        };
        try (var sip = new DatagramSocket(new InetSocketAddress("127.0.0.1",0));
             var business = new DatagramSocket(new InetSocketAddress("127.0.0.1",0))) {
            business.setSoTimeout(3000);
            var dialog = new LoopbackDialog(sip,"9989",15980);
            dialog.remoteTag="peer";
            PeerHandoff.Binding saved=null;
            int[][] inputs={{65535},{65535,65534,0},{65535,0,1}};
            int[] expected={65536,1,2};
            for (int step=0;step<inputs.length;step++) {
                try (var media=new PeerAudio(out,new AtomicLong(1),saved,0)) {
                    active.publish(dialog,media,business.getLocalPort(),false,1);
                    assertEquals(12,Files.size(file));
                    media.start(business.getLocalPort(),false,false);
                    media.offer(1,new byte[320]);
                    business.receive(new DatagramPacket(new byte[172],172));
                    for (int seq:inputs[step]) {
                        var block=ByteBuffer.allocate(172);
                        block.putShort((short)0x8000).putShort((short)seq).putInt(seq*160).putInt(28);
                        business.send(new DatagramPacket(block.array(),172,new InetSocketAddress("127.0.0.1",media.port())));
                    }
                    assertEquals(8000,heard.poll(3,java.util.concurrent.TimeUnit.SECONDS));
                    assertNull(heard.poll(100,java.util.concurrent.TimeUnit.MILLISECONDS));
                    var progress=ByteBuffer.wrap(Files.readAllBytes(file));
                    assertEquals(expected[step],progress.getInt(Long.BYTES));
                    saved=new PeerHandoff.Binding(1,1,sip.getLocalPort(),media.port(),business.getLocalPort(),
                            false,dialog.call,dialog.branch,"peer",media.ssrc(),progress.getLong(0));
                }
            }
            try (var broken=new PeerAudio(out,new AtomicLong(1),saved,0);
                 var fresh=new PeerAudio(out,new AtomicLong(1))) {
                var invalid=ByteBuffer.allocate(12).putInt(8,65537);
                assertThrows(IOException.class,()->broken.checkpoint(invalid));
                fresh.checkpoint(invalid);
                assertEquals(0,invalid.getInt(8));
            }
        } finally {
            active.release();
        }
        assertFalse(Files.exists(file));
    }

    @Test void onlyOneClaimPerExitedOwnerAndAllMarkersCleaned(@TempDir Path root) throws Exception {
        var a = new PeerHandoff(root,ID,"9921","p-"+TICKET);
        var b = new PeerHandoff(root,ID,"9921","s-"+TICKET);
        var c = new PeerHandoff(root,ID,"9921","s-"+TICKET);
        var observer = new PeerHandoff(root,ID,"9921","s-"+TICKET);
        a.reserve();
        assertThrows(IOException.class, () -> a.claim(101));
        b.claim(101);
        assertThrows(IOException.class, () -> c.claim(101));
        c.claim(102);
        assertThrows(IOException.class, () -> observer.claim(101));
        assertThrows(IOException.class, () -> observer.claim(102));
        observer.release();
        assertEquals("102", Files.readString(root.resolve(ID+"-"+TICKET).resolve("taken")));
        c.release();
        assertFalse(Files.exists(root.resolve(ID+"-"+TICKET)));
    }

    @Test void missingAndMalformedStateNeverStartsAReplacementCall(@TempDir Path root) throws Exception {
        var backup=new PeerHandoff(root,ID,"9927","s-"+TICKET);
        var area=Files.createDirectory(root.resolve(ID+"-"+TICKET));
        Files.writeString(area.resolve("dialog"),"not a dialog");
        assertThrows(IOException.class,backup::read);
        Files.write(area.resolve("clock"),ByteBuffer.allocate(8).putLong(0x1234abcdL).array());
        var call=UUID.randomUUID().toString();
        var branch="z9hG4bK"+UUID.randomUUID();
        String prefix="9927\n1\n3\n49002\n49004\n49006\n0\n"+call+"\n"+branch+"\n";
        Files.writeString(area.resolve("dialog"),prefix+"invalid tag\n24");
        assertThrows(IOException.class,backup::read);
        Files.writeString(area.resolve("dialog"),prefix+"valid\n24");
        var binding=backup.read();
        assertEquals(0x1234abcdL,binding.next());
        assertEquals(3,binding.revision());
        assertNull(backup.awaitExit(binding,new AtomicBoolean(true)));
        assertFalse(Files.exists(area.resolve("taken")));
    }
}
