package com.remond.speechgateway.provider.atd.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DetectorEventsTest {
    private final DetectorEvents events = new DetectorEvents();

    private static ObjectNode tick(int index, String token) {
        return JsonNodeFactory.instance.objectNode().put("type", "tick").put("k", index)
                .put("end_ms", 320L * (index + 1)).put("token", token).put("playing", false);
    }

    private JsonNode accept(int index, String token) {
        return events.accept(tick(index, token)).path("events");
    }

    @Test void recognitionBoundaryClearsOldSpeechWithoutSkippingProtocolValidation() {
        assertFalse(accept(0,"taken").isEmpty());
        assertTrue(events.accept(tick(1,"taken"),960).path("events").isEmpty());
        assertThrows(IllegalStateException.class,()->events.accept(tick(3,"silent"),960));
        assertTrue(events.accept(tick(2,"speak"),960).path("events").isEmpty());
        assertTrue(events.accept(tick(3,"turn_end"),960).path("events").isEmpty());
        var next=events.accept(tick(4,"taken"),960).path("events");
        assertEquals(1280,next.get(0).path("start_ms").asLong());
    }

    @Test void rejectsMalformedTicksWithoutConsumingTheClockOrTrustingRemoteEvents() {
        for (JsonNode bad : new JsonNode[] {
                tick(1, "taken"), tick(0, "unknown"), tick(0, "taken").put("k", 0.0),
                tick(0, "taken").put("end_ms", "320"), tick(0, "taken").put("end_ms", 300),
                tick(0, "taken").put("playing", 0), JsonNodeFactory.instance.arrayNode()}) {
            assertThrows(IllegalStateException.class, () -> events.accept(bad));
        }
        ObjectNode forged = tick(0, "silent");
        forged.putArray("events").addObject().put("type", "turn_start");
        assertTrue(events.accept(forged).path("events").isEmpty());
        assertThrows(IllegalStateException.class, () -> events.accept(tick(0, "taken")));
        assertEquals(320, accept(1, "taken").get(0).path("start_ms").longValue());
    }

    @Test void playingBackchannelWaitsForTakeAndRecoversContiguousOnset() {
        assertTrue(accept(0, "silent").isEmpty());
        assertTrue(events.accept(tick(1, "backchannel").put("playing", true)).path("events").isEmpty());
        assertTrue(accept(2, "speak").isEmpty());
        JsonNode start = accept(3, "taken");
        assertEquals("turn_start", start.get(0).path("type").asText());
        assertEquals(320, start.get(0).path("start_ms").longValue());
        assertEquals("eager", accept(4, "eager").get(0).path("type").asText());
        assertTrue(accept(5, "eager").isEmpty());
        assertEquals("resumed", accept(6, "resumed").get(0).path("type").asText());
        assertTrue(accept(7, "resumed").isEmpty());
        assertEquals("model", accept(8, "turn_end").get(0).path("trigger").asText());
        assertTrue(accept(9, "turn_end").isEmpty());
        assertEquals(3200, accept(10, "backchannel").get(0).path("start_ms").longValue());
    }

    @Test void resetDropsUnclaimedAudioAndPreservesAnActiveTurn() {
        ObjectNode reset = tick(0, "speak");
        reset.putObject("context_reset").put("reason", "window");
        assertEquals("context_reset", events.accept(reset).at("/events/0/type").asText());
        assertTrue(accept(1, "turn_end").isEmpty());
        accept(2, "speak");
        JsonNode recovered = accept(3, "eager");
        assertEquals(640, recovered.at("/0/start_ms").asInt());
        assertEquals("eager", recovered.at("/1/type").asText());
        ObjectNode active = tick(4, "silent");
        active.putObject("context_reset");
        assertEquals("context_reset", events.accept(active).at("/events/0/type").asText());
        JsonNode confirmed = events.accept(tick(5, "turn_end").put("rule", "eager_confirm_turn_end"));
        assertEquals(1, confirmed.path("events").size());
        assertEquals("derived", confirmed.at("/events/0/trigger").asText());
    }

    @Test void quietTimeoutRequiresSixTicksAndDoesNotOverridePendingEager() {
        accept(0, "taken");
        for (int i = 1; i < 6; i++) assertTrue(accept(i, "silent").isEmpty());
        assertEquals("timeout", accept(6, "silent").at("/0/trigger").asText());
        accept(7, "taken");
        accept(8, "eager");
        for (int i = 9; i < 16; i++) assertTrue(accept(i, "silent").isEmpty());
        assertEquals("timeout", events.accept(tick(16, "turn_end").put("rule", "silence_timeout_turn_end"))
                .at("/events/0/trigger").asText());
    }
}
