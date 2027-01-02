package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.remond.speechgateway.routing.DirectPolicy;
import com.remond.speechgateway.domain.SessionSnapshot;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.DirectDirectory;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.server.ResponseStatusException;

class CallControlPoolTest {
    private final SessionManager sessions=mock(SessionManager.class);
    private final DirectDirectory directory=mock(DirectDirectory.class);
    private CallControl control;

    @BeforeEach void setup() {
        var policy=mock(DirectPolicy.class);
        when(directory.assistanceSeat()).thenReturn("7001");
        when(directory.assistancePool()).thenReturn(Set.of("7001","7002"));
        when(directory.bridgeRoute()).thenReturn("9899");
        when(directory.authorized("admin")).thenReturn(true);
        for (var n:Set.of("7001","7002","7003")) {
            when(directory.browser(n)).thenReturn(true);
            when(directory.known(n)).thenReturn(true);
            when(directory.seatAccess(n,"key-"+n)).thenReturn(true);
        }
        control=new CallControl(sessions,directory,policy,null);
    }
    @AfterEach void stop() { if (control!=null) control.shutdown(); }

    private GatewaySession caller(String id) {
        var call=mock(GatewaySession.class);
        var view=mock(SessionSnapshot.class);
        when(call.id()).thenReturn(id);
        when(call.trace()).thenReturn(com.remond.speechgateway.operations.TraceHub.Leg.OFF);
        when(call.isActive()).thenReturn(true);
        when(call.answered()).thenReturn(true);
        when(call.snapshot()).thenReturn(view);
        when(view.calledNumber()).thenReturn("9901");
        when(sessions.require(id)).thenReturn(call);
        return call;
    }

    private CallControl.Waiting waiting(String seat) { return control.waiting("key-"+seat,seat); }
    private Object take(String seat,String id) {
        try { return control.accept("key-"+seat,seat,id); }
        catch (ResponseStatusException denied) { return denied.getStatusCode().value(); }
    }

    @Test void queueWakesAllEligibleSeatsButDeliversToOnlyOne() {
        var waiter=(DeferredResult<?>)control.incoming("key-7002","7002");
        var one=control.assist(caller("a"),"join",null,null);
        assertEquals(one.id(),((CallControl.Waiting)waiter.getResult()).next());
        var two=control.assist(caller("b"),"join",null,null);
        assertEquals(2,waiting("7001").count());
        assertEquals(0,waiting("7003").count());
        assertThrows(ResponseStatusException.class,()->control.waiting("key-7001","7002"));
        assertEquals(409,take("7002",two.id()));
        var left=CompletableFuture.supplyAsync(()->take("7001",one.id()));
        var right=take("7002",one.id());
        String winner=right instanceof CallControl.Claim?"7002":"7001";
        String next=winner.equals("7001")?"7002":"7001";
        assertEquals(409,winner.equals("7001")?right:left.join());
        var claim=(CallControl.Claim)(winner.equals("7001")?left.join():right);
        assertTrue(waiting(winner).busy());
        assertEquals(two.id(),waiting(next).next());
        assertNull(control.pickup(next,claim.ticket()));
        assertNotNull(control.pickup(winner,claim.ticket()));
        assertInstanceOf(CallControl.Claim.class,take(next,two.id()));
        assertEquals(winner,control.get("admin",one.id()).target());
    }

    @Test void decliningDoesNotEndAnotherSeatsOfferAndExplicitTargetsStayPrivate() {
        var first=caller("a");
        var one=control.assist(first,"join",null,null);
        control.reject("key-7001","7001",one.id());
        verify(first,never()).resume();
        assertEquals(0,waiting("7001").count());
        assertEquals(one.id(),waiting("7002").next());
        control.reject("key-7002","7002",one.id());
        verify(first).resume();
        caller("b");
        var directed=control.transfer("admin","b",new CallControl.Dial("7001",""));
        assertEquals(directed.id(),waiting("7001").next());
        assertEquals(0,waiting("7002").count());
        assertEquals(409,take("7002",directed.id()));
    }

    @Test void mirrorKeepsSeatOccupiedAfterOwnerExit(@TempDir Path root) {
        try (var a=SeatLease.acquire(root,18279,"7001",false);
             var b=SeatLease.acquire(root,18278,"7001",true);
             var other=SeatLease.acquire(root,18278,"7002",false)) {
            assertNotNull(a);
            assertNotNull(b);
            assertNotNull(other);
            a.close();
            assertNull(SeatLease.acquire(root,18279,"7001",false));
            try (var restored=SeatLease.acquire(root,18279,"7001",true)) { assertNotNull(restored); }
        }
        try (var reopened=SeatLease.acquire(root,18278,"7001",false)) { assertNotNull(reopened); }
        assertNull(SeatLease.acquire(root,0,"7002",false));
        assertNull(SeatLease.acquire(root,18279,"..",false));
    }
}
