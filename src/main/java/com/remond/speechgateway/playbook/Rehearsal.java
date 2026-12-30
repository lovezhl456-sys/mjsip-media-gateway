package com.remond.speechgateway.playbook;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 每次从同一份源文件及事件重演。没有定时线程、语音通道、坐席连接、真实业务与文件写入。 */
public final class Rehearsal implements FlowPort {
    public record Step(String type, String value, long reference) {}
    public record Line(long prompt, String scene, String text) {}
    public record Waiting(long token, Action action, String suggested) {}
    public record View(String scene, boolean ended, long now, long remaining, long prompt, boolean readyToConfirm,
                       String transaction, Map<String, String> fields, List<Event> events, List<Line> lines,
                       List<Waiting> waiting) {}

    private final CallFlow flow;
    private final Booking booking;
    private final List<Event> events = new ArrayList<>();
    private final List<Line> lines = new ArrayList<>();
    private final Map<Long, Waiting> pending = new LinkedHashMap<>();
    private long now, timer, due;

    public Rehearsal(Playbook book, Booking booking) {
        this.booking = booking;
        flow = new CallFlow(book, this, booking);
        flow.start();
    }

    public View replay(List<Step> steps) {
        if (steps == null || steps.size() > 160) throw new IllegalArgumentException("一次模拟最多 160 步");
        for (var step : steps) apply(step);
        return view();
    }

    public View view() {
        return new View(flow.scene(), flow.ended(), now, timer == 0 ? 0 : due - now, flow.prompt(),
                flow.confirmation() != 0, flow.transaction(), booking.facts().values(), List.copyOf(events),
                List.copyOf(lines), List.copyOf(pending.values()));
    }

    public void apply(Step step) {
        if (step == null || step.type() == null || flow.ended()) throw invalid();
        String value = step.value() == null ? "" : step.value().strip();
        if (value.length() > 160) throw invalid();
        switch (step.type()) {
            case "key" -> {
                if (!value.matches("[0-9*#]{1,20}")) throw invalid();
                for (int i = 0; i < value.length(); i++) flow.key(value.substring(i, i + 1));
            }
            case "speech" -> {
                if (value.isBlank()) throw invalid();
                long eligible = flow.confirmation();
                if (flow.prompt() != 0) flow.interrupted(flow.prompt());
                flow.speech(value, eligible);
            }
            case "sent", "interrupt" -> {
                if (flow.prompt() == 0 || step.reference() != flow.prompt()) throw invalid();
                if (step.type().equals("sent")) flow.delivered(step.reference());
                else flow.interrupted(step.reference());
            }
            case "elapse" -> {
                if (!value.matches("[0-9]{1,6}")) throw invalid();
                long until = now + Integer.parseInt(value);
                while (!flow.ended() && timer != 0 && due <= until) {
                    now = due;
                    long expired = timer;
                    timer = due = 0;
                    flow.timeout(expired);
                }
                now = until;
            }
            case "result" -> complete(step.reference(), value);
            default -> throw invalid();
        }
    }

    private void complete(long token, String outcome) {
        Waiting item = pending.get(token);
        if (item == null) throw invalid();
        if (item.action() == Action.TRANSFER) {
            if (flow.inService() ? !outcome.equals("returned_to_ai") :
                    !Set.of("queued", "answering", "bridged", "busy", "rejected", "unavailable", "timeout", "cancelled")
                            .contains(outcome)) throw invalid();
            if (!Set.of("queued", "answering", "bridged").contains(outcome)) pending.remove(token);
            flow.seat(token, outcome, "simulation");
        } else {
            Set<String> allowed = item.action() == Action.LOOKUP
                    ? Set.of("shipped", "missing", "ambiguous", "unauthorized", "unavailable", "503", "timeout")
                    : Set.of("accepted", "rejected", "unknown", "unavailable", "timeout");
            if (!allowed.contains(outcome)) throw invalid();
            boolean uncertain = item.action() == Action.SUBMIT && Set.of("unknown", "timeout").contains(outcome);
            if (!uncertain) pending.remove(token);
            String result = uncertain ? "unknown" : Set.of("503", "timeout").contains(outcome) ? "unavailable" : outcome;
            flow.result(token, result, outcome);
        }
    }

    private IllegalArgumentException invalid() { return new IllegalArgumentException("这一步与当前演练不符，请重置后再试"); }
    @Override public long nowMillis() { return now; }
    @Override public void say(long prompt, String text) { lines.add(new Line(prompt, flow.scene(), text)); }
    @Override public void cancelAudio(long prompt) {}
    @Override public void timer(long id, long delay) { timer = id; due = now + delay; }
    @Override public void request(Request request) {
        String suggestion = switch (request.action()) {
            case TRANSFER -> "unavailable";
            case LOOKUP -> PlaybookSamples.order(request.fields().get("order_suffix"));
            case SUBMIT -> "accepted";
        };
        pending.put(request.token(), new Waiting(request.token(), request.action(), suggestion));
    }
    @Override public void cancelSeat(long id) { complete(id, "cancelled"); }
    @Override public void trace(Event event) { events.add(event); }
    @Override public void hangup() { pending.clear(); }
}
