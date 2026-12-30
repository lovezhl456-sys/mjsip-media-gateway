package com.remond.speechgateway.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

public record SessionStartedEvent(
        @JsonProperty("session_id") String sessionId,
        long generation) implements ControlEvent {
}
