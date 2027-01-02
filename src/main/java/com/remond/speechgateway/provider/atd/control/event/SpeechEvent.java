package com.remond.speechgateway.provider.atd.control.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BinaryNode;
import java.util.Base64;

/** 协议只在此处解码。可选耗时和计费用量交给各自的诊断读取器。 */
public sealed interface SpeechEvent {
    enum Signal implements SpeechEvent {
        STALE, ASR_SUPERSEDED, ASR_FAILED, ASR_CACHED, ASR_DECODING,
        DRAFT_FAILED, DRAFT_REUSE, DRAFT_MISS, DRAFT_FIRST, LOCAL_REUSE, LOCAL_REPLY
    }
    record Ready(boolean draftTts) implements SpeechEvent {}
    record ProviderError(String reason) implements SpeechEvent {}
    record CallFailed(String reason) implements SpeechEvent {}
    record ReplyFailed(String reason) implements SpeechEvent {}
    record Progress(JsonNode timing) implements SpeechEvent {}
    record Hint(String intent, String text) implements SpeechEvent {}
    record Recognition(long revision, String text, boolean terminal, String intent,
                       boolean measurementConflict, JsonNode timing) implements SpeechEvent {}
    record Usage(JsonNode value) implements SpeechEvent {}
    record DraftAudio(String reason, JsonNode timing) implements SpeechEvent {}
    record ModelTiming(JsonNode timing) implements SpeechEvent {}
    record Resource(double physicalGiB) implements SpeechEvent {}

    sealed interface Output extends SpeechEvent {}
    record Segment(String text) implements Output {}
    record Done(String finish, String audit, String raw) implements Output {}
    record TtsFailed(String text) implements Output {}
    record Audio(String text, String preview, byte[] pcm, JsonNode timing) implements Output {}
    record First() implements Output {}

    static SpeechEvent read(JsonNode data, boolean current) {
        String type = data.path("type").asText();
        String text = data.path("text").asText("");
        return switch (type) {
            case "ready" -> new Ready(data.path("draft_tts").asBoolean(false));
            case "error" -> new ProviderError(data.path("reason").asText());
            case "call.failed" -> new CallFailed(data.path("reason").asText());
            case "asr.superseded" -> Signal.ASR_SUPERSEDED;
            case "asr.failed" -> Signal.ASR_FAILED;
            case "reply.failed" -> new ReplyFailed(data.path("reason").asText());
            case "asr.progress" -> new Progress(data.path("timing"));
            case "asr.hint" -> new Hint(data.path("intent").asText(), text);
            case "asr.cached" -> Signal.ASR_CACHED;
            case "asr.decoding" -> Signal.ASR_DECODING;
            case "asr.partial", "asr.final" -> new Recognition(data.path("revision").asLong(), text,
                    type.equals("asr.final"), data.path("intent").asText("unknown"),
                    data.path("measurement_conflict").asBoolean(false), data.path("timing"));
            case "usage" -> new Usage(data);
            case "draft.audio" -> new DraftAudio(data.path("reason").asText(""), data.path("timing"));
            case "model.timing" -> new ModelTiming(data.path("timing"));
            case "resource" -> new Resource(data.path("physical_gib").asDouble());
            case "draft.failed" -> Signal.DRAFT_FAILED;
            case "draft.reuse" -> Signal.DRAFT_REUSE;
            case "draft.miss" -> Signal.DRAFT_MISS;
            case "reply.local.reuse" -> Signal.LOCAL_REUSE;
            case "reply.local" -> Signal.LOCAL_REPLY;
            case "draft.first" -> Signal.DRAFT_FIRST;
            // 已撤销代次的迟到正文或 PCM 不得再触发解码错误，尤其不能结束新一轮。
            case "reply.segment" -> current ? segment(data.path("text")) : Signal.STALE;
            case "reply.done" -> current ? new Done(data.path("finish").asText(""),
                    data.path("audit").asText(""), data.path("raw").asText("")) : Signal.STALE;
            case "tts.failed" -> current ? new TtsFailed(text) : Signal.STALE;
            case "tts.pcm" -> current ? new Audio(text, data.path("draft_audio").asText(""),
                    pcm(data.path("pcm")), data.path("timing")) : Signal.STALE;
            case "reply.first" -> current ? new First() : Signal.STALE;
            default -> throw new IllegalArgumentException("unknown speech event");
        };
    }

    private static Segment segment(JsonNode text) {
        if (!text.isTextual() || text.textValue().length() > 1500)
            throw new IllegalArgumentException("invalid segment");
        return new Segment(text.textValue());
    }

    private static byte[] pcm(JsonNode data) {
        byte[] pcm;
        if (data instanceof BinaryNode binary) pcm = binary.binaryValue();
        else if (data.isTextual()) pcm = Base64.getDecoder().decode(data.textValue());
        else throw new IllegalArgumentException("missing PCM");
        if (pcm.length % 2 != 0) throw new IllegalArgumentException("misaligned PCM");
        return pcm;
    }
}
