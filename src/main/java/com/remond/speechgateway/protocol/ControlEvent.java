package com.remond.speechgateway.protocol;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * WebSocket JSON 控制消息的闭集。Jackson 类型标注保证调用方无需额外配置
 * ObjectMapper 就能以 {@code type} 作为判别字段。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = SessionStartedEvent.class, name = "session_started"),
        @JsonSubTypes.Type(value = InterruptEvent.class, name = "interrupt"),
        @JsonSubTypes.Type(value = GenerationChangedEvent.class, name = "generation_changed"),
        @JsonSubTypes.Type(value = DtmfEvent.class, name = "dtmf"),
        @JsonSubTypes.Type(value = ErrorEvent.class, name = "error"),
        @JsonSubTypes.Type(value = TranscriptEvent.class, name = "transcript")
})
public sealed interface ControlEvent permits
        SessionStartedEvent,
        InterruptEvent,
        GenerationChangedEvent,
        DtmfEvent,
        ErrorEvent,
        TranscriptEvent {
}
