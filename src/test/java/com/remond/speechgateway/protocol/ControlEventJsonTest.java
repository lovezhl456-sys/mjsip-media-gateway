package com.remond.speechgateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ControlEventJsonTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @ParameterizedTest
    @MethodSource("events")
    void serializesAndDeserializesWithoutCustomObjectMapperConfiguration(
            ControlEvent event,
            String expectedType) throws Exception {
        String json = objectMapper.writeValueAsString(event);
        JsonNode tree = objectMapper.readTree(json);

        assertThat(tree.path("type").asText()).isEqualTo(expectedType);
        assertThat(objectMapper.readValue(json, ControlEvent.class)).isEqualTo(event);
    }

    @Test
    void usesFrozenSnakeCaseWireNames() throws Exception {
        JsonNode started = objectMapper.readTree(
                objectMapper.writeValueAsString(new SessionStartedEvent("demo-call", 1)));
        assertThat(started.path("session_id").asText()).isEqualTo("demo-call");

        JsonNode dtmf = objectMapper.readTree(
                objectMapper.writeValueAsString(new DtmfEvent("demo-call", 2, "5", 100)));
        assertThat(dtmf.path("session_id").asText()).isEqualTo("demo-call");
        assertThat(dtmf.path("duration_ms").asInt()).isEqualTo(100);
    }

    private static Stream<Arguments> events() {
        return Stream.of(
                Arguments.of(new SessionStartedEvent("demo-call", 1), "session_started"),
                Arguments.of(new InterruptEvent(2, "user_speech_started"), "interrupt"),
                Arguments.of(
                        new GenerationChangedEvent("demo-call", 2, "user_speech_started"),
                        "generation_changed"),
                Arguments.of(new DtmfEvent("demo-call", 2, "5", 100), "dtmf"),
                Arguments.of(new ErrorEvent("unsupported control event"), "error"));
    }
}
