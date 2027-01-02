package com.remond.speechgateway.media.webrtc;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class IcePolicyTest {
    @Test void defaultIgnoresUnarmedExternalConfiguration() {
        var ice=new IcePolicy(new MockEnvironment().withProperty("gateway.ice.turn","turn:relay.invalid:3478")
                .withProperty("gateway.ice.candidate","192.0.2.80"));
        assertEquals("127.0.0.1",ice.candidate());
        assertEquals(List.of(),ice.configuration().get("iceServers"));
        assertEquals(false,ice.capabilities().get("turn"));
    }

    @Test void relayOnlyUsesExpiringPerRequestEntriesAndNeverReturnsSharedSecret() {
        String shared=UUID.randomUUID().toString();
        var ice=new IcePolicy(new MockEnvironment().withProperty("gateway.ice.mode","relay")
                .withProperty("gateway.ice.stun","stun:stun.invalid:3478")
                .withProperty("gateway.ice.turn","turns:relay.invalid:5349?transport=tcp")
                .withProperty("gateway.ice.candidate","192.0.2.20")
                .withProperty("MJSIP_TURN_SECRET",shared));
        long before=Instant.now().getEpochSecond();
        var one=ice.configuration();
        assertEquals("relay",one.get("iceTransportPolicy"));
        assertNotEquals(one,ice.configuration());
        assertEquals("192.0.2.20",ice.candidate());
        assertFalse(ice.capabilities().toString().contains("relay.invalid"));
        assertFalse(one.toString().contains(shared));
        var list=(List<?>)one.get("iceServers");
        assertEquals(1,list.size());
        String name=(String)((Map<?,?>)list.getFirst()).get("username");
        long expiry=Long.parseLong(name.split(":")[0]);
        assertTrue(expiry>=before+600 && expiry<=Instant.now().getEpochSecond()+600);
    }

    @Test void rejectsInvalidUrlsAndIncompleteModesWithoutLeakingTheirInput() {
        for(String url:List.of("","turn:bad@host.invalid:123","turns:host.invalid?transport=udp","turn:host.invalid:65536",
                "turn:127.0.0.1:2200\r\na=ice","https://host.invalid","turn:a..b","turn:bad.invalid/path")) {
            var env=new MockEnvironment().withProperty("gateway.ice.mode","relay").withProperty("gateway.ice.turn",url)
                    .withProperty("MJSIP_TURN_SECRET",UUID.randomUUID().toString());
            assertThrows(IllegalArgumentException.class,()->new IcePolicy(env));
        }
        for(String address:List.of("224.0.0.1","1.2.3.4:444","0.0.0.0","host.invalid","10.0.0.1\r\na=ice","127.1"))
            assertThrows(IllegalArgumentException.class,()->IcePolicy.ipv4(address));
        var noSecret=new MockEnvironment().withProperty("gateway.ice.mode","all")
                .withProperty("gateway.ice.turn","turn:relay.invalid:3478");
        assertThrows(IllegalArgumentException.class,()->new IcePolicy(noSecret));
    }
}
