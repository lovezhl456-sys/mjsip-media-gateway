package com.remond.speechgateway.playbook.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.PlaybookSamples;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 固定合同、回环地址、独立动作。剧本和主叫均不能传入端口、路径、授权信息或任意请求体。 */
public final class BusinessAdapter {
    public record Result(String outcome, String reason) {}
    private static final Set<String> ORDER = Set.of("shipped", "missing", "ambiguous", "unauthorized", "unavailable");
    private static final Set<String> BOOKING = Set.of("accepted", "rejected", "unknown");
    private final ObjectMapper json;
    private final int port, timeout;

    public BusinessAdapter(ObjectMapper json, int port, int timeout) {
        if (port != 0 && (port < 1024 || port > 65535) || timeout < 200 || timeout > 10000)
            throw new IllegalArgumentException("剧本业务服务端口或超时无效");
        this.port = port;
        this.timeout = timeout;
        this.json = json;
    }

    public boolean demo() { return port == 0; }
    int timeoutMillis() { return timeout; }

    Result lookup(String id, String suffix) {
        if (suffix == null || !suffix.matches("[0-9]{1,18}")) return new Result("unavailable", "invalid_input");
        if (demo()) {
            String status = PlaybookSamples.order(suffix);
            return new Result(status, status.equals("unavailable") ? "http_503" : "sample");
        }
        return post("order", id, Map.of("order_suffix", suffix), ORDER, "unavailable");
    }

    Result submit(String id, Map<String, String> facts) {
        if (!facts.keySet().containsAll(Set.of("day", "time", "party"))
                || !Set.of("day", "time", "party", "seat").containsAll(facts.keySet()))
            return new Result("unavailable", "invalid_input");
        if (demo()) return new Result("accepted", "sample");
        return post("booking", id, facts, BOOKING, "unknown");
    }

    public boolean notify(String id, Map<String, Object> report) {
        return !demo() && "received".equals(post("summary", id, report, Set.of("received"), "pending").outcome());
    }

    private Result post(String path, String id, Map<String, ?> data, Set<String> allowed, String failure) {
        HttpURLConnection call = null;
        try {
            byte[] bytes = json.writeValueAsBytes(Map.of("eventId", id, "data", data));
            call = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/playbook/" + path)
                    .toURL().openConnection(Proxy.NO_PROXY);
            call.setInstanceFollowRedirects(false);
            call.setConnectTimeout(timeout);
            // 语音等待超时后，已送出的预约再等一个窗口，仅收回执，不再放音或重新提交。
            int receiptWindow = path.equals("booking") ? timeout * 2 : timeout;
            call.setReadTimeout(receiptWindow);
            call.setRequestMethod("POST");
            call.setDoOutput(true);
            call.setFixedLengthStreamingMode(bytes.length);
            call.setRequestProperty("Idempotency-Key", id);
            call.setRequestProperty("Content-Type", "application/json");
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(receiptWindow);
            try (var out = call.getOutputStream()) { out.write(bytes); }
            int status = call.getResponseCode();
            if (status != 200) {
                if (path.equals("order") && (status == 401 || status == 403))
                    return new Result("unauthorized", "http_" + status);
                return new Result(failure, "http_" + status);
            }
            if (call.getContentLengthLong() > 4096) return new Result(failure, "invalid_body");
            byte[] buffer = new byte[4097];
            int size = 0;
            try (var input = call.getInputStream()) {
                while (size < buffer.length) {
                    if (System.nanoTime() >= deadline) throw new SocketTimeoutException();
                    int count = input.read(buffer, size, buffer.length - size);
                    if (count < 0) break;
                    size += count;
                }
            }
            if (size > 4096) return new Result(failure, "invalid_body");
            var response = json.readTree(new String(buffer, 0, size, StandardCharsets.UTF_8));
            String value = response == null ? "" : response.path("outcome").asText();
            if (!allowed.contains(value) || !id.equals(response.path("eventId").asText()))
                return new Result(failure, "invalid_receipt");
            return new Result(value, "receipt");
        } catch (SocketTimeoutException timeout) {
            return new Result(failure, "timeout");
        } catch (IOException | RuntimeException failed) {
            return new Result(failure, "io_failure");
        } finally {
            if (call != null) call.disconnect();
        }
    }
}
