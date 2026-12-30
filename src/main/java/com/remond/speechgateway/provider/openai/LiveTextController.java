package com.remond.speechgateway.provider.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.openai.LunaOrderAgent.Message;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 每通一个本机管道进程。复用网关的委派、转写对齐和撤回逻辑，不接 SIP 或外部合成器。 */
public final class LiveTextController implements LiveClientDialogue.NativeReply {
    private static final int MAX_INPUT_BYTES = 65536;
    private static final int MAX_OUTPUT_BYTES = 131072;
    private final PrintStream protocol;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();

    private LiveTextController(PrintStream protocol) {
        this.protocol = protocol;
    }

    private synchronized void send(Object value) {
        try {
            byte[] line = json.writeValueAsBytes(value);
            if (line.length >= MAX_OUTPUT_BYTES) throw new IOException("reply event too large");
            protocol.writeBytes(line);
            protocol.write('\n');
            if (protocol.checkError()) throw new IOException("output pipe closed");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override public String request(String id, List<Message> history) throws Exception {
        var answer = new CompletableFuture<String>();
        if (pending.putIfAbsent(id, answer) != null) throw new IOException("duplicate request");
        boolean sent = false;
        try {
            if (Thread.interrupted()) throw new InterruptedException();
            send(Map.of("type", "request", "id", id, "messages", history));
            sent = true;
            return answer.get(16, TimeUnit.SECONDS);
        } finally {
            pending.remove(id);
            if (sent && !answer.isDone()) send(Map.of("type", "cancel", "id", id));
        }
    }

    @Override public void completed(String id, String text) {
        send(Map.of("type", "commentary", "id", id, "content", text));
    }

    @Override public void failed(String id, String reason) {
        send(Map.of("type", "failed", "id", id, "reason", reason));
    }

    private void handle(JsonNode event, LiveClientDialogue dialogue) throws IOException {
        switch (event.path("type").asText()) {
            case "session.input_transcript.delta" -> dialogue.transcript(event);
            case "session.delegation.created" -> dialogue.delegated(event);
            case "interrupt" -> dialogue.interruptExternally(() -> 0);
            case "spoken" -> dialogue.spoken(event.path("text").asText());
            case "result" -> {
                var result = pending.get(event.path("id").asText());
                if (result != null) result.complete(event.path("content").asText());
            }
            default -> throw new IOException("unsupported event");
        }
    }

    // 先限制 UTF-8 行长度，再解析事件。截断的末行不能作为完整请求派发。
    private void consume(BufferedInputStream in, LiveClientDialogue dialogue) throws IOException {
        byte[] line = new byte[MAX_INPUT_BYTES];
        int length = 0;
        int value;
        while ((value = in.read()) != -1) {
            if (value == '\n') {
                JsonNode event = json.readTree(line, 0, length);
                if (event == null || !event.isObject()) throw new IOException("invalid event");
                handle(event, dialogue);
                length = 0;
            } else {
                if (length == line.length - 1) throw new IOException("event too large");
                line[length++] = (byte) value;
            }
        }
        if (length != 0) throw new IOException("incomplete event");
    }

    public static void main(String[] args) throws Exception {
        // 此入口只在独立子进程执行。保留原始管道，避免打包后的日志实现向调用者写入非 JSON 行。
        var output = System.out;
        System.setOut(System.err);
        try {
            new LiveTextController(output).run();
        } finally {
            System.setOut(output);
        }
    }

    private void run() throws IOException {
        var pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2));
        var clock = new ScheduledThreadPoolExecutor(1);
        clock.setRemoveOnCancelPolicy(true);
        var workers = new LiveClientDialogue.Workers(pool, pool, new Semaphore(1));
        try (var dialogue = new LiveClientDialogue("workbench", this, workers, clock);
             var in = new BufferedInputStream(System.in)) {
            send(Map.of("type", "ready", "version", "mjsip-live-text-1"));
            consume(in, dialogue);
        } finally {
            pool.shutdownNow();
            clock.shutdownNow();
        }
    }
}
