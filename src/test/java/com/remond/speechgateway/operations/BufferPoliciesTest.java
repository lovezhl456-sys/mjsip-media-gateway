package com.remond.speechgateway.operations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class BufferPoliciesTest {
    @TempDir Path dir;

    private BufferPolicies load() throws Exception {
        var route=new SipRoutingProperties.Route(SpeechSettings.Mode.ATD_CASCADE,null,null,null,null,false,false,"local",null);
        return new BufferPolicies(new GatewayProperties(null,null,null),
                new SipRoutingProperties(Map.of("9989",route),Map.of()),new ObjectMapper(),dir.toString(),true,true);
    }

    @Test void missingTransportOrProfileCannotBecomeAnInternalFailure() throws Exception {
        var store = load();
        for (var choice : java.util.List.of(new BufferPolicies.Choice("9989", null, "local", null),
                new BufferPolicies.Choice("9989", "udp", null, null))) {
            assertThrows(IllegalArgumentException.class, () -> store.save(new BufferPolicies.Change(0, choice)));
        }
        assertEquals(0, store.select("9989", "udp").revision());
    }

    @Test void routeOverridesAreIndependentAndImmutable() throws Exception {
        var store=load();
        var a=store.select("9989","udp");
        assertEquals(20,a.requested());
        assertEquals(50,store.select(null,"udp").requested());
        var change=new BufferPolicies.Change(0,new BufferPolicies.Choice("9989","udp","wan",null));
        store.save(change);
        assertThrows(IllegalStateException.class,()->store.save(change));
        assertEquals(20,a.requested());
        assertEquals(20,store.select("9989","webrtc").requested());
        assertEquals(3,store.select("9989","ws").frames());
        var reboot=load();
        assertEquals(100,reboot.select("9989","udp").requested());
        reboot.save(new BufferPolicies.Change(1,new BufferPolicies.Choice("9989","ws","custom",4)));
        assertEquals(4,load().select("9989","ws").frames());
        assertThrows(IllegalArgumentException.class,()->reboot.save(
                new BufferPolicies.Change(2,new BufferPolicies.Choice("9989","ws","custom",60))));
        reboot.save(new BufferPolicies.Change(2,new BufferPolicies.Choice("9989","udp","inherit",null)));
        assertEquals("route",load().select("9989","udp").source());
    }

    @Test void mediaOverridesSurviveRestartWithoutReplacingTheRouteBuffer() throws Exception {
        var store=load();
        var before=store.select("9989","udp");
        var settings=new com.remond.speechgateway.config.MediaPolicy("adaptive","g711","off");
        store.save(new BufferPolicies.Change(0,new BufferPolicies.Choice("9989","udp","inherit",null,settings)));
        var after=load().select("9989","udp");
        assertEquals(20,after.requested());
        assertEquals("route",after.source());
        assertEquals(settings,after.settings());
        assertTrue(after.effective().adaptive());
        assertFalse(after.effective().extended());
        assertNotEquals(before.revision(),after.revision());
        assertEquals("inherit",before.settings().pacing());
        assertThrows(IllegalArgumentException.class,()->store.save(new BufferPolicies.Change(1,
                new BufferPolicies.Choice("9989","ws","lan",null,settings))));
        assertThrows(IllegalArgumentException.class,()->new com.remond.speechgateway.config.MediaPolicy("invalid","g711","off"));
        store.save(new BufferPolicies.Change(1,new BufferPolicies.Choice("9989","udp","inherit",null)));
        assertEquals(before.settings(),load().select("9989","udp").settings());
    }
}
