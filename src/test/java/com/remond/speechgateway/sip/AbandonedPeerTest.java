package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AbandonedPeerTest {
    @TempDir Path root;
    private static final String ID="probe-"+"e".repeat(32), CODE="a".repeat(32);
    private static final int RTP=PeerSockets.FIRST;
    private static final long EXPIRED=Integer.MAX_VALUE;

    private PeerHandoff.Binding state(long pid,int rtp,int sip) {
        return new PeerHandoff.Binding(pid,1,sip,rtp,43400,false,UUID.randomUUID().toString(),
                "z9hG4bK"+UUID.randomUUID(),"remote",2,8);
    }

    private PeerHandoff pair() { return new PeerHandoff(root,ID,"9921","s-"+CODE); }

    @Test void neverRetiresLiveOwnersOrUnconfirmedExits() throws Exception {
        long self=ProcessHandle.current().pid();
        Files.createFile(root.resolve("exited-"+self));
        assertFalse(AbandonedPeer.retire(root,pair(),state(self,RTP,RTP+2),"9921",15972));
        var old=state(EXPIRED,RTP,RTP+2);
        assertFalse(AbandonedPeer.retire(root,pair(),old,"9921",15972));
        Files.createSymbolicLink(root.resolve("exited-"+EXPIRED),root.resolve("exited-"+self));
        assertFalse(AbandonedPeer.retire(root,pair(),old,"9921",15972));
    }

    @Test void routeAndPortGroupsAreRestrictedBeforeAccessingAnInnerDialog() throws Exception {
        Files.createFile(root.resolve("exited-"+EXPIRED));
        var old=state(EXPIRED,RTP,RTP+2);
        assertFalse(AbandonedPeer.retire(root,pair(),old,"9921",5072));
        assertFalse(AbandonedPeer.retire(root,pair(),old,"bad",15972));
        assertThrows(IOException.class,()->pair().openLease(state(EXPIRED,RTP-4,RTP-2)));
        assertThrows(IOException.class,()->pair().openLease(state(EXPIRED,RTP,RTP+1)));
        assertThrows(IOException.class,()->pair().openLease(state(EXPIRED,RTP+512,RTP+514)));
    }

    @Test void onlyHolderOfMatchingPortReservationMayWaitOrCleanUp() throws Exception {
        var old=state(EXPIRED,RTP,RTP+2);
        var file=root.resolve("ports-"+RTP);
        Files.writeString(file,ID+"-"+"b".repeat(32));
        assertThrows(IOException.class,()->pair().openLease(old));
        var real=Files.writeString(root.resolve("other"),ID+"-"+CODE);
        Files.delete(file);
        Files.createSymbolicLink(file,real);
        assertThrows(IOException.class,()->pair().openLease(old));
        Files.delete(file);
        Files.writeString(file,ID+"-"+CODE);
        Files.createFile(root.resolve("exited-"+EXPIRED));
        try (var lease=pair().openLease(old); var lock=lease.tryLock()) {
            assertNotNull(lock);
            var ran=new AtomicBoolean();
            assertThrows(IOException.class,()->pair().awaitGuarded(old,new AtomicBoolean(false),()->ran.set(true)));
            assertFalse(ran.get());
            assertThrows(OverlappingFileLockException.class,()->AbandonedPeer.retire(root,pair(),old,"9921",15972));
        }
        assertNull(pair().awaitGuarded(old,new AtomicBoolean(true)));
        assertEquals(ID+"-"+CODE,Files.readString(file));
    }
}
