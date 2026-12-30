package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerSocketsTest {
    @TempDir Path root;
    private static final String TICKET = "d".repeat(32);
    private final AtomicBoolean stopped = new AtomicBoolean();

    private PeerHandoff setup(String suffix,boolean standby) {
        return new PeerHandoff(root,"probe-"+suffix.repeat(32),"9921",(standby?"s-":"p-")+TICKET);
    }

    private PeerSockets open(PeerHandoff pairing,PeerHandoff.Binding saved) throws Exception {
        return PeerSockets.open(null,new AtomicLong(1),pairing,saved,stopped);
    }

    private PeerHandoff.Binding binding(int base) {
        return new PeerHandoff.Binding(42,1,base+2,base,19562,false,UUID.randomUUID().toString(),
                "z9hG4bK"+UUID.randomUUID(),"ok",31,0);
    }

    private int original() throws Exception {
        var a=setup("a",false);
        a.reserve();
        try (var socket=open(a,null)) {
            int base=socket.media().port();
            assertEquals(base+2,socket.sip().getLocalPort());
            return base;
        }
    }

    @Test void sameBatchCannotTakePortsDuringGapAndOtherCallsCannotInherit() throws Exception {
        int base=original();
        var b=setup("b",false);
        b.reserve();
        try {
            assertFalse(b.reservePorts(base,false));
            assertThrows(IOException.class,()->open(b,binding(base)));
            try (var sockets=open(b,null)) {
                assertNotEquals(base,sockets.media().port());
            }
        } finally { b.release(); }
        var next=setup("a",true);
        next.claim(42);
        try (var sockets=open(next,binding(base))) {
            assertEquals(base,sockets.media().port());
            assertEquals(base+2,sockets.sip().getLocalPort());
        } finally { next.release(); }
        assertFalse(Files.exists(root.resolve("ports-"+base)));
    }

    @Test void shortContentionOnSipOrEitherMediaPortRebindsOnlyTheOriginalGroup() throws Exception {
        int base=original();
        for (int offset : new int[]{2,0,1}) {
            var replacement=setup("a",true);
            replacement.claim(51+offset);
            try (var other=new DatagramSocket(new InetSocketAddress("127.0.0.1",base+offset))) {
                assertThrows(BindException.class,()->new DatagramSocket(new InetSocketAddress("127.0.0.1",base+offset)));
                Thread done=new Thread(()->{
                    try { Thread.sleep(45); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    other.close();
                });
                done.start();
                try (var sockets=open(replacement,binding(base))) {
                    assertEquals(base,sockets.media().port());
                    assertEquals(base+2,sockets.sip().getLocalPort());
                } finally { done.join(); }
            }
            if (offset==1) replacement.release();
        }
        try (var all=Files.list(root)) { assertEquals(0,all.count()); }
    }

    @Test void permanentConflictDoesNotChangePortOrDisplaceAnotherSocket() throws Exception {
        int base=original();
        var replacement=setup("a",true);
        replacement.claim(42);
        try (var other=new DatagramSocket(new InetSocketAddress("127.0.0.1",base+1))) {
            assertThrows(BindException.class,()->open(replacement,binding(base)));
            assertFalse(other.isClosed());
            try (var media=new DatagramSocket(new InetSocketAddress("127.0.0.1",base));
                 var sip=new DatagramSocket(new InetSocketAddress("127.0.0.1",base+2))) {
                assertTrue(media.isBound() && sip.isBound());
            }
        } finally { replacement.release(); }
    }

    @Test void staleStateAndHangupCannotStartAnotherCall() throws Exception {
        int base=original();
        var replacement=setup("a",true);
        replacement.claim(42);
        try {
            assertThrows(IOException.class,()->open(replacement,binding(30000)));
            stopped.set(true);
            assertThrows(InterruptedException.class,()->open(replacement,binding(base)));
        } finally { replacement.release(); }
        assertFalse(Files.exists(root.resolve("ports-"+base)));
    }

    @Test void newCallsSkipConflictsAndFailWhenAllSlotsAreReserved() throws Exception {
        var pair=setup("f",false);
        pair.reserve();
        var slots=new ArrayList<Path>();
        for (int i=0;i<PeerSockets.SLOTS;i++)
            slots.add(Files.createFile(root.resolve("ports-"+(PeerSockets.FIRST+i*4))));
        try {
            assertThrows(BindException.class,()->open(pair,null));
            assertTrue(slots.stream().allMatch(Files::exists));
        } finally { pair.release(); }
    }
}
