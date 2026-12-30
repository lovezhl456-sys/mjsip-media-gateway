package com.remond.speechgateway.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

public record DtmfEvent(
        @JsonProperty("session_id") String sessionId,
        long generation,
        String digit,
        @JsonProperty("duration_ms") int durationMs) implements ControlEvent {
}
