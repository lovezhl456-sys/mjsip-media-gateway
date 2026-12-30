package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SeatRearmTest {
    @TempDir Path root;
    private static final String GROUP="1".repeat(32), LIVE="a".repeat(32), OLD="b".repeat(32),
            NEW="c".repeat(32), LATER="d".repeat(32);
    private static final SeatPass.Reservation RESERVATION = new SeatPass.Reservation(
            UUID.randomUUID().toString(),"probe-"+"2".repeat(32),"3".repeat(32),"7001");

    private SeatRearm rearm() { return new SeatRearm(new SeatPass(root,GROUP,LIVE),OLD); }

    @Test void onlyAcceptsConfirmedReplacementAndNeverReissuesForSameInstance() {
        var bridge=rearm();
        assertFalse(bridge.offer(OLD,OLD,RESERVATION,0));
        assertFalse(bridge.offer(NEW,OLD,RESERVATION,0));
        assertFalse(bridge.offer(LIVE,LIVE,RESERVATION,0));
        assertFalse(bridge.offer("", "",RESERVATION,0));
        assertTrue(bridge.offer(NEW,NEW,RESERVATION,0));
        assertFalse(bridge.offer(NEW,NEW,RESERVATION,1));
        var picked=bridge.take(NEW,18279,2);
        assertEquals(NEW,picked.partnerInstance());
        assertEquals(18279,picked.partnerPort());
        assertNull(bridge.take(NEW,18279,2));
        assertEquals(RESERVATION,new SeatPass(root,GROUP,NEW).redeem(picked.backupTicket(),LIVE,"7001",3));
        assertTrue(bridge.offer(LATER,LATER,RESERVATION,4));
        assertNotNull(bridge.take(LATER,18279,4));
    }

    @Test void twoPollsReceiveOneGrantAndCancelRevokesEvenDeliveredTicket() {
        var bridge=rearm();
        assertTrue(bridge.offer(NEW,NEW,RESERVATION,0));
        var pending=CompletableFuture.supplyAsync(()->bridge.take(NEW,18279,1));
        var second=bridge.take(NEW,18279,2);
        var first=pending.join();
        assertNotEquals(first==null,second==null);
        var only=first==null ? second : first;
        bridge.cancel();
        assertFalse(Files.exists(root.resolve(only.backupTicket())));
    }

    @Test void expiredOrStaleReplacementCannotLeaveAnUnusedTicket() throws IOException {
        for (int i=0;i<4;i++) {
            var bridge=rearm();
            assertTrue(bridge.offer(NEW,NEW,RESERVATION,100));
            if (i==0) assertNull(bridge.take(LATER,18279,101));
            if (i==1) assertNull(bridge.take(NEW,18279,99));
            if (i==2) bridge.expire(12101);
            if (i==3) assertNull(bridge.take(NEW,18279,12101));
            assertNull(bridge.take(NEW,18279,120));
            try(var files=Files.list(root)) { assertEquals(0,files.count()); }
        }
    }

    @Test void delayedSeatRejectionDoesNotCancelAYoungerAttempt() {
        var bridge=rearm();
        assertTrue(bridge.offer(NEW,NEW,RESERVATION,1));
        bridge.reject(NEW);
        assertNull(bridge.failedInstance());
        var ticket=bridge.take(NEW,18279,2);
        bridge.reject(OLD);
        assertTrue(Files.exists(root.resolve(ticket.backupTicket())));
        bridge.reject(NEW);
        assertEquals(NEW,bridge.failedInstance());
        assertFalse(Files.exists(root.resolve(ticket.backupTicket())));
        assertTrue(bridge.offer(LATER,LATER,RESERVATION,3));
        var next=bridge.take(LATER,18279,4);
        bridge.reject(NEW);
        assertNull(bridge.failedInstance());
        assertTrue(Files.exists(root.resolve(next.backupTicket())));
    }

    @Test void replacingOutstandingTicketRevokesOnlyItsOwnFile() throws IOException {
        var bridge=rearm();
        var other=new SeatPass(root,GROUP,LIVE).issue(NEW,RESERVATION,100);
        assertTrue(bridge.offer(NEW,NEW,RESERVATION,100));
        var old=bridge.take(NEW,18279,100);
        assertTrue(bridge.offer(LATER,LATER,RESERVATION,200));
        assertFalse(Files.exists(root.resolve(old.backupTicket())));
        assertTrue(Files.isRegularFile(root.resolve(other)));
        assertNotNull(bridge.take(LATER,18279,201));
    }
}
