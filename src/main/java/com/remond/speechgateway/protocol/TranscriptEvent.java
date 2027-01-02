package com.remond.speechgateway.protocol;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 新客户端使用 session_id。兼容期继续发送同值的 sessionId。 */
public record TranscriptEvent(@JsonProperty("session_id") String sessionId, long generation, String text)
        implements ControlEvent {
    @JsonProperty("sessionId") public String legacyId() { return sessionId; }

    @JsonCreator
    static TranscriptEvent read(@JsonProperty("session_id") String id, @JsonProperty("sessionId") String legacy,
            @JsonProperty("generation") long generation, @JsonProperty("text") String text) {
        if (id != null && legacy != null && !id.equals(legacy)) {
            throw new IllegalArgumentException("transcript session id mismatch");
        }
        return new TranscriptEvent(id != null ? id : legacy, generation, text);
    }
}
