package com.remond.speechgateway.provider.moss;

import com.fasterxml.jackson.databind.JsonNode;
import com.remond.speechgateway.provider.SpeechBackend.TranslationCaption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The call loop owns the map. HTTP callers read an immutable, bounded snapshot. */
final class MossCaptions {
    private static final int LIMIT = 64;
    private final Map<String, TranslationCaption> captions = new LinkedHashMap<>();
    private volatile List<TranslationCaption> snapshot = List.of();

    List<TranslationCaption> snapshot() {
        return snapshot;
    }

    void source(JsonNode data, boolean complete) {
        String turn = data.path("turn").asText();
        if (!turn.isBlank()) {
            put("source:" + turn, new TranslationCaption("source", turn, "", data.path("text").asText(), complete));
        }
    }

    void translation(JsonNode data, boolean complete) {
        String run = data.path("run_id").asText();
        if (!run.isBlank()) {
            put("translation:" + run, new TranslationCaption("translation", data.path("source_turn").asText(),
                    run, data.path("text").asText(), complete));
        }
    }

    void discard(String run) {
        captions.remove("translation:" + run);
        snapshot = List.copyOf(captions.values());
    }

    private void put(String key, TranslationCaption value) {
        TranslationCaption previous = captions.get(key);
        if (value.text().isBlank() || (previous != null && previous.complete() && !value.complete())) {
            return;
        }
        captions.put(key, value);
        if (captions.size() > LIMIT) {
            captions.remove(captions.keySet().iterator().next());
        }
        snapshot = List.copyOf(captions.values());
    }
}
