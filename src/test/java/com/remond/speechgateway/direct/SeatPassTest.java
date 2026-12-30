package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SeatPassTest {
    @TempDir Path root;
    private static final String GROUP = "1".repeat(32);
    private static final String A = "a".repeat(32);
    private static final String B = "b".repeat(32);
    private static final SeatPass.Reservation CALL = new SeatPass.Reservation(
            UUID.randomUUID().toString(),"probe-"+"2".repeat(32),"3".repeat(32),"7001");

    @Test
    void onlyTheBoundPairAndSeatCanRedeemOnce() throws IOException {
        var source = new SeatPass(root,GROUP,A);
        var peer = new SeatPass(root,GROUP,B);
        var token = source.issue(B,CALL,1000);
        assertNull(source.redeem(token,B,"7001",1000));
        assertNull(new SeatPass(root,A,B).redeem(token,A,"7001",1000));
        assertNull(new SeatPass(root,GROUP,GROUP).redeem(token,A,"7001",1000));
        assertNull(peer.redeem(token,GROUP,"7001",1000));
        assertNull(peer.redeem(token,A,"7002",1000));
        assertEquals(CALL,peer.redeem(token,A,"7001",1100));
        assertNull(peer.redeem(token,A,"7001",1100));
        assertFalse(Files.exists(root.resolve(token)));
    }

    @Test
    void expiryCancellationAndMalformedKeysCannotAuthorizeCalls() throws IOException {
        var source = new SeatPass(root,GROUP,A);
        var peer = new SeatPass(root,GROUP,B);
        assertThrows(IOException.class,()->source.issue(A,CALL,100));
        assertThrows(IOException.class,()->source.issue("",CALL,100));
        var token = source.issue(B,CALL,1000);
        assertNull(peer.redeem(token,A,"7001",900));
        assertNull(peer.redeem(token,A,"7001",13001));
        assertNull(peer.redeem("seat-../../test",A,"7001",1100));
        source.revoke(token);
        assertNull(peer.redeem(token,A,"7001",1001));
    }

    @Test
    void parallelRedemptionHasOnlyOneWinnerAcrossInstances() throws Exception {
        var first=new SeatPass(root,GROUP,B);
        var second=new SeatPass(root,GROUP,B);
        var source=new SeatPass(root,GROUP,A);
        for (int n=0;n<64;n++) {
            String ticket=source.issue(B,CALL,1000);
            var gate=new java.util.concurrent.CountDownLatch(1);
            var job=CompletableFuture.supplyAsync(()->{
                try { gate.await(); } catch (InterruptedException lost) { throw new AssertionError(lost); }
                return first.redeem(ticket,A,"7001",1200);
            });
            gate.countDown();
            var other=second.redeem(ticket,A,"7001",1200);
            assertNotEquals(job.join()==null,other==null);
            assertNull(first.redeem(ticket,A,"7001",1201));
        }
        try (var files=Files.list(root)) { assertEquals(0,files.count()); }
    }

    @Test
    void twoClaimantsNeverGetTwoGrants() throws IOException {
        var peer = new SeatPass(root,GROUP,B);
        var token = new SeatPass(root,GROUP,A).issue(B,CALL,1000);
        var first = CompletableFuture.supplyAsync(()->peer.redeem(token,A,"7001",1200));
        var second = peer.redeem(token,A,"7001",1200);
        assertNotEquals(first.join()==null,second==null);
    }

    @Test
    void failedIssuerOnlyLosesTheUnclaimedTicketForThisReservation() throws IOException {
        var source = new SeatPass(root,GROUP,A);
        var peer = new SeatPass(root,GROUP,B);
        var other = new SeatPass.Reservation(UUID.randomUUID().toString(),CALL.caller(),CALL.pair(),CALL.seat());
        var ticket = source.issue(B,CALL,1000);
        var otherTicket = source.issue(B,other,1000);
        var unrelated = new SeatPass(root,A,GROUP).issue(B,CALL,1000);
        var anotherInstance = source.issue(GROUP,CALL,1000);
        var link = Files.createSymbolicLink(root.resolve("seat-"+UUID.randomUUID()),root.resolve(ticket));
        var partial = Files.writeString(root.resolve("seat-"+UUID.randomUUID()),"incomplete");
        peer.releaseReservation(CALL.id());
        peer.releaseReservation(CALL.id());
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.exists(partial));
        assertFalse(Files.exists(root.resolve(ticket)));
        assertNull(peer.redeem(ticket,A,"7001",1200));
        assertEquals(other,peer.redeem(otherTicket,A,"7001",1200));
        assertEquals(CALL,new SeatPass(root,A,B).redeem(unrelated,GROUP,"7001",1200));
        assertEquals(CALL,new SeatPass(root,GROUP,GROUP).redeem(anotherInstance,A,"7001",1200));
    }

    @Test
    void symlinkIsNeverReadOrDeleted() throws IOException {
        var source = new SeatPass(root,GROUP,A);
        var peer = new SeatPass(root,GROUP,B);
        var token = source.issue(B,CALL,1000);
        var link = "seat-"+UUID.randomUUID();
        Files.createSymbolicLink(root.resolve(link),root.resolve(token));
        assertNull(peer.redeem(link,A,"7001",1200));
        source.revoke(link);
        assertTrue(Files.isSymbolicLink(root.resolve(link)));
        assertTrue(Files.isRegularFile(root.resolve(token)));
    }
}
