package com.remond.speechgateway.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public record SpeechStatus(State state, @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {
    public static final SpeechStatus WAITING_AGENT = new SpeechStatus(State.WAITING_AGENT, null);
    public static final SpeechStatus CONNECTING = new SpeechStatus(State.CONNECTING, null);
    public static final SpeechStatus READY = new SpeechStatus(State.READY, null);

    public static SpeechStatus degraded(String reason) {
        return new SpeechStatus(State.DEGRADED, reason);
    }

    public static SpeechStatus unavailable(String reason) {
        return new SpeechStatus(State.UNAVAILABLE, reason);
    }

    public enum State {
        WAITING_AGENT, CONNECTING, READY, DEGRADED, UNAVAILABLE;

        @JsonValue
        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
