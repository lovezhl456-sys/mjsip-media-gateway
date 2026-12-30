package com.remond.speechgateway.sip;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TelephoneSeatTest {
    @Test void browserCannotClaimAProbeOrOutdatedAdmission(@TempDir Path root) throws Exception {
        var local=new java.net.InetSocketAddress("127.0.0.1",8080);
        var marker=Files.writeString(root.resolve("ready"),"a".repeat(32));
        var seat=new TelephoneSeat(marker.toString(),"",true);
        assertEquals(503,seat.admitBrowser(this,local));
        assertEquals(403,new TelephoneSeat(null,"b".repeat(32),true).admitBrowser(this,local));
        assertEquals(403,new TelephoneSeat(null).admitBrowser(this,local));
        Files.writeString(marker,"open");
        assertEquals(403,seat.admitBrowser(this,new java.net.InetSocketAddress("192.0.2.1",8080)));
        assertEquals(0,seat.admitBrowser(this,local));
        var release=new java.util.concurrent.CompletableFuture<Void>();
        seat.releaseAfter(this,release);
        assertEquals(486,seat.claim(new Object(),"127.0.0.1:40000",""));
        release.complete(null);
        assertEquals(0,seat.claim(this,"127.0.0.1:40000",""));
        assertEquals(486,seat.admitBrowser(new Object(),local));
        seat.release(this);
        Files.setLastModifiedTime(marker,FileTime.fromMillis(System.currentTimeMillis()-9000));
        assertEquals(503,seat.admitBrowser(this,local));
    }

    @Test void onlyAnAuthenticatedChannelIsASyntheticCheck(@TempDir Path root) throws Exception {
        String supplied="c".repeat(32), address="127.0.0.1:40000";
        var marker=Files.writeString(root.resolve("admit"),"open");
        var seat=new TelephoneSeat(marker.toString());
        assertEquals(new TelephoneSeat.Admission(0,false),seat.admit(this,address,supplied));
        seat.release(this);
        Files.writeString(marker,supplied);
        assertEquals(new TelephoneSeat.Admission(503,false),seat.admit(this,address,"a".repeat(32)));
        assertEquals(new TelephoneSeat.Admission(0,true),seat.admit(this,address,supplied));
        assertEquals(new TelephoneSeat.Admission(486,false),seat.admit(new Object(),address,supplied));
        assertEquals(new TelephoneSeat.Admission(0,false),new TelephoneSeat(null).admit(this,address,supplied));
        var isolated=new TelephoneSeat(null,supplied);
        assertEquals(new TelephoneSeat.Admission(403,false),isolated.admit(this,address,""));
        assertEquals(new TelephoneSeat.Admission(0,true),isolated.admit(this,address,supplied));
    }

    @Test void noFlagLeavesExistingRoutesAlone() {
        var seat=new TelephoneSeat(null);
        assertEquals(0,seat.claim(this,"192.0.2.1:40000",""));
        assertEquals(0,seat.claim(new Object(),"127.0.0.1:40000",""));
        assertThrows(IllegalArgumentException.class,()->new TelephoneSeat("relative"));
    }

    @Test void isolatedTestNeverAcceptsUnrelatedCalls() {
        String channel="1".repeat(32);
        var seat=new TelephoneSeat(null,channel);
        assertFalse(seat.permits("","127.0.0.1:44000"));
        assertFalse(seat.permits("2".repeat(32),"127.0.0.1:44000"));
        assertFalse(seat.permits(channel,"192.0.2.3:44000"));
        assertTrue(seat.permits(channel,"127.0.0.1:44000"));
    }

    @Test void failedCleanupDoesNotReleaseTheSeat(@TempDir Path root) throws Exception {
        var marker = Files.writeString(root.resolve("ready"), "open");
        var seat = new TelephoneSeat(marker.toString());
        var complete = new java.util.concurrent.CompletableFuture<Void>();
        var failed = new java.util.concurrent.CompletableFuture<Void>();
        String loop = "127.0.0.1:40000";
        var next = new Object();
        assertEquals(0, seat.claim(this, loop, ""));
        seat.releaseAfter(this, complete);
        assertEquals(486, seat.claim(next, loop, ""));
        complete.complete(null);
        assertEquals(0, seat.claim(next, loop, ""));
        seat.releaseAfter(next, failed);
        failed.completeExceptionally(new IllegalStateException("media cleanup failed"));
        assertEquals(486, seat.claim(this, loop, ""));
    }

    @Test void guardedLeaseAndDrain(@TempDir Path root) throws Exception {
        var marker=root.resolve("ready");
        var seat=new TelephoneSeat(marker.toString());
        var other=new Object();
        String loop="127.0.0.1:40000";
        assertEquals(503,seat.claim(this,loop,""));
        String check="d".repeat(32);
        Files.writeString(marker,check);
        assertEquals(503,seat.claim(this,loop,""));
        assertEquals(0,seat.claim(this,loop,check));
        seat.release(this);
        Files.writeString(marker,"open");
        assertEquals(403,seat.claim(other,"127.0.0.10:40000",""));
        assertEquals(0,seat.claim(this,loop,""));
        seat.release(other);
        assertEquals(486,seat.claim(other,loop,""));
        seat.release(this);
        assertEquals(0,seat.claim(other,loop,""));
        seat.release(other);
        Files.setLastModifiedTime(marker,FileTime.fromMillis(System.currentTimeMillis()-9000));
        assertEquals(503,seat.claim(this,loop,""));
    }
}
