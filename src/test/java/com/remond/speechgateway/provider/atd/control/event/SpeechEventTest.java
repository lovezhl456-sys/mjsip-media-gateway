package com.remond.speechgateway.provider.atd.control.event;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class SpeechEventTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void staleMalformedPayloadCannotFailANewerTurn() {
        var late = json.createObjectNode().put("type", "tts.pcm").put("pcm", "invalid!");
        assertThat(SpeechEvent.read(late, false)).isEqualTo(SpeechEvent.Signal.STALE);
        assertThatThrownBy(() -> SpeechEvent.read(late, true)).isInstanceOf(IllegalArgumentException.class);
        late.put("pcm", new byte[3]);
        assertThatThrownBy(() -> SpeechEvent.read(late, true)).hasMessage("misaligned PCM");
        late.put("type", "reply.segment").put("text", "句".repeat(1501));
        assertThat(SpeechEvent.read(late, false)).isEqualTo(SpeechEvent.Signal.STALE);
        assertThatThrownBy(() -> SpeechEvent.read(late, true)).hasMessage("invalid segment");
        assertThatThrownBy(() -> SpeechEvent.read(late.put("type", "empty"), true))
                .hasMessage("unknown speech event");
    }

    @Test void localBinaryAndLegacyBase64CarryIdenticalAudio() {
        var body = json.createObjectNode().put("type", "tts.pcm").put("text", "第一句");
        for (var payload : java.util.List.of(body.deepCopy().put("pcm", "AQI="), body.put("pcm", new byte[]{1, 2}))) {
            var audio = (SpeechEvent.Audio) SpeechEvent.read(payload, true);
            assertThat(audio.pcm()).containsExactly(1, 2);
            assertThat(audio.text()).isEqualTo("第一句");
        }
    }

    @Test void recognitionDistinguishesPartialAndFinalWithMeasurementConflict() {
        var event = json.createObjectNode().put("type", "asr.partial").put("revision", 2)
                .put("measurement_conflict", true);
        var partial = (SpeechEvent.Recognition) SpeechEvent.read(event, false);
        assertThat(partial.terminal()).isFalse();
        assertThat(partial.intent()).isEqualTo("unknown");
        assertThat(partial.measurementConflict()).isTrue();
        var result = (SpeechEvent.Recognition) SpeechEvent.read(event.put("type", "asr.final"), false);
        assertThat(result.terminal()).isTrue();
        assertThat(result.revision()).isEqualTo(2);
    }
}
