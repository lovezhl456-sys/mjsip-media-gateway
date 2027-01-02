package com.remond.speechgateway.playbook.store;

import com.remond.speechgateway.support.JsonFiles;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.FlowPort.Event;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 仅供后台线程使用。收号、预约字段、完整原话、SIP 标识都不落在这里。 */
public final class RunStore {
    public record Receipt(String eventId, String outcome, String reason, long at) {}
    public record Report(String id, String number, String book, int version, long start, long end,
                         String scene, String reason, List<Event> events, int dropped) {
        public Report { events = List.copyOf(events); }
        public Map<String, Object> summary() {
            var sent = events.stream().filter(e -> e.event().equals("delivered"))
                    .map(e -> Map.of("scene", e.scene(), "prompt", e.reference())).toList();
            var actions = events.stream().filter(e -> e.event().equals("transaction") || e.event().equals("result")
                    || e.event().equals("seat_bridged")).toList();
            return Map.of("number", number, "book", book, "version", version, "scene", scene, "reason", reason,
                    "durationMs", Math.max(0, end - start), "delivered", sent, "actions", actions, "dropped", dropped);
        }
    }

    public record Envelope(Report report, String state, int attempts, long next) {}
    public record Entry(String id, String number, String book, int version, long start, long end, String scene,
                        String reason, String state, int attempts, int events, int dropped) {}
    public record Detail(Envelope run, List<Receipt> receipts) {}

    private final Path runs, receipts;
    private final JsonFiles files;
    private final List<Entry> latest = new ArrayList<>();
    private final Map<String, Long> pending = new java.util.concurrent.ConcurrentHashMap<>();

    public RunStore(Path directory, ObjectMapper json) throws IOException {
        runs = JsonFiles.directory(directory.resolve("runs"));
        receipts = JsonFiles.directory(directory.resolve("receipts"));
        files = new JsonFiles(json);
        try (var entries = Files.newDirectoryStream(runs, "*.json")) {
            for (Path item : entries) {
                var run = files.read(item, Envelope.class);
                if (!path(run.report().id()).equals(item)) throw new IOException("剧本运行编号不一致");
                index(run);
            }
        }
    }

    private Path path(String call) {
        if (!UUID.fromString(call).toString().equals(call)) throw new IllegalArgumentException("无效的通话编号");
        return runs.resolve(call + ".json");
    }

    private Path receipt(String id) {
        if (!id.matches("[a-f0-9-]{36}-[1-9][0-9]{0,12}")) throw new IllegalArgumentException("无效的请求编号");
        return receipts.resolve(id + ".json");
    }

    /** 发出前先占用业务事件。上次送出但未得到回执时，重开也不擅自发第二次。 */
    public synchronized Receipt reserve(String eventId) throws IOException {
        Path path = receipt(eventId);
        if (Files.exists(path)) return files.read(path, Receipt.class);
        record(eventId, "submitted", "awaiting_receipt");
        return null;
    }

    public synchronized void record(String eventId, String outcome, String reason) throws IOException {
        files.write(receipt(eventId), new Receipt(eventId, outcome, reason, System.currentTimeMillis()));
    }

    public void append(Report report, boolean local) throws IOException {
        Path file = path(report.id());
        if (Files.exists(file)) return;
        save(new Envelope(report, local ? "local" : "pending", 0, 0));
    }

    public Detail detail(String id) throws IOException {
        Envelope saved = files.read(path(id), Envelope.class);
        List<Receipt> results = new ArrayList<>();
        for (var event : saved.report().events()) {
            if (event.event().equals("requested") && event.detail().equals("SUBMIT")) {
                Path receipt = receipt(id + "-" + event.reference());
                if (Files.exists(receipt)) results.add(files.read(receipt, Receipt.class));
            }
        }
        return new Detail(saved, results);
    }

    public synchronized List<Entry> latest() { return List.copyOf(latest); }

    private void save(Envelope run) throws IOException {
        files.write(path(run.report().id()), run);
        index(run);
    }

    private synchronized void index(Envelope envelope) {
        Report run = envelope.report();
        if (envelope.state().equals("pending")) pending.put(run.id(), envelope.next());
        else pending.remove(run.id());
        latest.removeIf(entry -> entry.id().equals(run.id()));
        latest.add(new Entry(run.id(), run.number(), run.book(), run.version(), run.start(), run.end(), run.scene(),
                run.reason(), envelope.state(), envelope.attempts(), run.events().size(), run.dropped()));
        latest.sort(Comparator.comparingLong(Entry::end).reversed());
        if (latest.size() > 100) latest.removeLast();
    }

    /** 单一投递线程。中途退出时仍保留同一 eventId，接收方以该编号幂等落库。 */
    public boolean deliverNext(long now, java.util.function.BiPredicate<String, Map<String, Object>> send)
            throws IOException {
        var due = pending.entrySet().stream().filter(e -> e.getValue() <= now).min(Map.Entry.comparingByValue());
        if (due.isEmpty()) return false;
        String id = due.get().getKey();
        var run = files.read(path(id), Envelope.class);
        if (!run.state().equals("pending")) { pending.remove(id); return true; }
        boolean received = send.test(id, run.report().summary());
        int attempts = run.attempts() + 1;
        String state = received ? "received" : attempts >= 6 ? "failed" : "pending";
        save(new Envelope(run.report(), state, attempts,
                state.equals("pending") ? now + (1000L << Math.min(attempts, 8)) : 0));
        return true;
    }

    public void retry(String id) throws IOException {
        var run = files.read(path(id), Envelope.class);
        if (!run.state().equals("failed")) throw new IllegalArgumentException("只可重投已耗尽重试次数的摘要");
        save(new Envelope(run.report(), "pending", 0, 0));
    }
}
