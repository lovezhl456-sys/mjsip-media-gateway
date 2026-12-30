package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel.Finish;
import com.remond.speechgateway.llm.LanguageModel.Tokens;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/** 只接受单个文本候选。严格区分流正常收尾和中途无内容断流。 */
final class ChatStream {
    private final ObjectReader json;
    private final String expectedModel;
    private Finish finish;
    private Tokens tokens;
    private boolean complete;
    private int contentSize;
    private int remaining = 512 * 1024;

    ChatStream(ObjectMapper json, String expectedModel) {
        this.json = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.expectedModel = expectedModel;
    }

    Tokens tokens() { return complete ? tokens : null; }

    Finish read(InputStream channel, Consumer<String> delta, BooleanSupplier aborted) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(channel, StandardCharsets.UTF_8.newDecoder()));
        var line = new StringBuilder();
        var data = new StringBuilder();
        while (true) {
            if (aborted.getAsBoolean()) throw new java.io.InterruptedIOException("请求已撤回");
            int ch = reader.read();
            if (--remaining < 0) throw invalid();
            if (ch != '\n' && ch != -1) {
                if (line.length() >= 65536) throw invalid();
                if (ch != '\r') line.append((char)ch);
                continue;
            }
            if (line.toString().startsWith("data:")) {
                if (!data.isEmpty()) data.append('\n');
                data.append(line.substring(5).stripLeading());
            }
            boolean flush = line.isEmpty() || ch == -1;
            line.setLength(0);
            if (flush && !data.isEmpty()) {
                String event = data.toString().strip();
                data.setLength(0);
                if ("[DONE]".equals(event)) break;
                accept(event, delta);
            }
            if (ch == -1) break;
        }
        if (finish == null) throw invalid();
        complete = true;
        return finish;
    }

    private void accept(String line, Consumer<String> onText) throws IOException {
        JsonNode packet;
        try { packet = json.readTree(line); }
        catch (IOException invalidJson) { throw invalid(); }
        if (packet == null || !packet.isObject() || packet.hasNonNull("error")
                || packet.hasNonNull("model") && !expectedModel.equals(packet.path("model").asText())) throw invalid();
        String pending = "";
        JsonNode choices = packet.path("choices");
        if (!choices.isArray() || choices.size() > 1) throw invalid();
        if (!choices.isEmpty()) {
            JsonNode choice = choices.get(0);
            if (finish != null || !choice.isObject()
                    || choice.has("index") && count(choice.get("index")) != 0) throw invalid();
            JsonNode delta = choice.path("delta");
            if (choice.has("delta") && !delta.isObject()
                    || delta.has("role") && !"assistant".equals(delta.get("role").asText())
                    || delta.hasNonNull("tool_calls") || delta.hasNonNull("function_call")
                    || delta.hasNonNull("reasoning_content") && (!delta.get("reasoning_content").isTextual()
                        || !delta.get("reasoning_content").textValue().isEmpty())) throw invalid();
            if (delta.hasNonNull("content")) {
                JsonNode text = delta.get("content");
                if (!text.isTextual() || (contentSize += text.textValue().length()) > 4096) throw invalid();
                pending = text.textValue();
            }
            if (choice.hasNonNull("finish_reason")) {
                finish = switch (choice.get("finish_reason").asText()) {
                    case "stop" -> Finish.STOP;
                    case "length" -> Finish.LENGTH;
                    default -> throw invalid();
                };
            }
        }
        if (packet.hasNonNull("usage")) {
            JsonNode usage = packet.get("usage");
            long input = count(usage.get("prompt_tokens"));
            long output = count(usage.get("completion_tokens"));
            if (tokens != null || finish == null || input == 0 || contentSize > 0 && output == 0) throw invalid();
            JsonNode details = usage.path("prompt_tokens_details");
            long cached = details.hasNonNull("cached_tokens") ? count(details.get("cached_tokens")) : 0;
            long writes = details.hasNonNull("cache_write_tokens") ? count(details.get("cache_write_tokens")) : 0;
            if (cached + writes > input) throw invalid();
            tokens = new Tokens(input, output, cached, writes);
        }
        if (!pending.isEmpty()) onText.accept(pending);
    }

    private static int count(JsonNode n) throws IOException {
        if (n == null || !n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 0) throw invalid();
        return n.intValue();
    }

    private static IOException invalid() { return new IOException("模型返回的流式协议无效"); }
}
