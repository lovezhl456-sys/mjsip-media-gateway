package com.remond.speechgateway.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GenerationChangedEvent(
        @JsonProperty("session_id") String sessionId,
        long generation,
        String reason) implements ControlEvent {
}
