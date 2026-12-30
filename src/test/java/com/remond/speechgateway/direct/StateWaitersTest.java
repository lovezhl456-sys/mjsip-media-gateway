package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class StateWaitersTest {
    @Test void notifiesOnlyOneChangeOnTheIntendedCall() {
        var changes = new StateWaiters<String>();
        var a = changes.next("a","queued");
        var b = changes.next("b","queued");
        var secondTab = changes.next("a","queued");
        changes.publish("a","answering");
        changes.publish("a","bridged");
        assertEquals("answering",a.getResult());
        assertEquals("answering",secondTab.getResult());
        assertFalse(b.hasResult());
        changes.close();
        assertInstanceOf(ResponseStatusException.class,b.getResult());
        assertEquals(503,assertThrows(ResponseStatusException.class,
                () -> changes.next("new","queued")).getStatusCode().value());
    }

    @Test void capsLongPollAndReleasesCapacityOnNotification() {
        var changes = new StateWaiters<String>();
        for(int i=0;i<4;i++) changes.next("a","queued");
        assertEquals(429,assertThrows(ResponseStatusException.class,
                () -> changes.next("a","queued")).getStatusCode().value());
        changes.publish("a","active");
        for(int i=0;i<64;i++) changes.next("call-"+i,"queued");
        assertThrows(ResponseStatusException.class, () -> changes.next("new","queued"));
        changes.publish("call-21","active");
        assertFalse(changes.next("new","queued").hasResult());
        changes.close();
    }
}
