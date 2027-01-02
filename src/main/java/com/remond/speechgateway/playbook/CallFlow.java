package com.remond.speechgateway.playbook;

import static com.remond.speechgateway.playbook.FlowPort.Action;
import static com.remond.speechgateway.playbook.Playbook.Kind;
import static com.remond.speechgateway.playbook.Playbook.Scene;

import com.remond.speechgateway.digits.DigitCollector;
import java.util.Map;
import java.util.Set;

/** 一通电话一个实例。由 ATD 通话线程或模拟器串行消费，只有端口可以发起副作用。 */
public final class CallFlow {
    private static final int MAX_TRANSITIONS = 128, MAX_FAILURES = 6;
    private final Playbook book;
    private final FlowPort port;
    private final Booking booking;
    private DigitCollector digits;
    private String scene = "", resume, collector, transaction = "none";
    private Scene node;
    private long serial, sequence, prompt, timer, deadline, action, seat, submitted;
    private long confirming, confirmed;
    private int retries, failures, transitions;
    private boolean ended, returning, paused;
    private long startMs;

    public CallFlow(Playbook book, FlowPort port, Booking booking) {
        this.book = book;
        this.port = port;
        this.booking = booking;
        resume = book.initial();
    }

    public void start() {
        if (node == null && !ended) {
            startMs = port.nowMillis();
            enter(book.initial(), "answered", 0, Map.of());
        }
    }

    public String scene() { return scene; }
    public boolean ended() { return ended; }
    public long prompt() { return prompt; }
    public long confirmation() { return confirmed; }
    public String transaction() { return transaction; }
    public boolean inService() { return node != null && node.kind() == Kind.SERVICE; }

    private void event(String kind, String target, long ref, String detail) {
        port.trace(new FlowPort.Event(++sequence, scene, kind, target, ref, detail,
                Math.max(0, port.nowMillis() - startMs)));
    }

    private void go(String event) { go(event, Map.of()); }

    private void go(String event, Map<String, String> fields) {
        String target = node.target(event);
        if (target == null) throw new IllegalStateException("未登记的场景事件");
        if (target.equals("resume_previous")) target = resume;
        enter(target, event, action, fields);
    }

    private void enter(String target, String reason, long ref, Map<String, String> fields) {
        enter(target, reason, ref, fields, "");
    }

    private void enter(String target, String reason, long ref, Map<String, String> fields, String initialBooking) {
        if (ended) return;
        if (++transitions > MAX_TRANSITIONS || failures >= MAX_FAILURES) { finish("limit"); return; }
        invalidate();
        event(reason, target, ref, "");
        scene = target;
        paused = false;
        node = book.scene(scene);
        action = 0;
        retries = 0;
        deadline = 0;
        if (digits!=null) digits.reset();
        confirmed = 0;
        if (node.kind() == Kind.MENU || node.kind() == Kind.COLLECT || node.kind() == Kind.BOOKING) resume = scene;
        switch (node.kind()) {
            case COLLECT -> {
                digits=new DigitCollector(node.rule());
                collector = scene;
                say(node.say(), 0);
            }
            case MENU, SAY -> say(reason.equals("awaiting_receipt")
                    ? "请求已经送出，还不能确认结果或撤销，请勿重复提交。" + node.say() : node.say(), 0);
            case END -> {
                if (node.say().isEmpty()) finish("end_call");
                else say(node.say(), 0);
            }
            case LOOKUP -> request(Action.LOOKUP, fields);
            case BOOKING -> {
                if (!returning) booking.clear();
                if (Set.of("submitted", "unknown", "accepted").contains(transaction)) {
                    event("duplicate_blocked", scene, submitted, transaction);
                    if (scene.equals(book.initial())) finish("duplicate_blocked");
                    else enter(book.initial(), "return_to_start", submitted, Map.of());
                    return;
                }
                if (!initialBooking.isEmpty()) edit(initialBooking, FlowInput.compact(initialBooking), 0);
                else if (returning && !booking.facts().values().isEmpty()) askBooking("");
                else say(node.say(), 0);
            }
            case SUBMIT -> {
                transaction = "submitted";
                request(Action.SUBMIT, fields);
                submitted = action;
            }
            case TRANSFER -> {
                request(Action.TRANSFER, Map.of());
                seat = action;
            }
            case SERVICE -> event("seat_active", scene, seat, "");
        }
        returning = false;
    }

    private void request(Action kind, Map<String, String> fields) {
        action = ++serial;
        event("requested", scene, action, kind.name());
        port.request(new FlowPort.Request(action, kind, fields));
    }

    private void invalidate() {
        disarm();
        if (prompt != 0) {
            long old = prompt;
            prompt = 0;
            confirming = 0;
            event("prompt_revoked", scene, old, "input_or_transition");
            port.cancelAudio(old);
        }
    }

    private void disarm() {
        if (timer != 0) port.timer(0, 0);
        timer = 0;
    }

    private void say(String text, long revision) {
        if (suspended) return;
        invalidate();
        confirmed = 0;
        confirming = revision;
        prompt = ++serial;
        event("prompt", scene, prompt, revision == 0 ? "" : "confirmation");
        String line = text.replace("{{digits}}", Integer.toString(node.digits()))
                .replace("{{remaining}}", Integer.toString(Math.max(0, node.retries() - retries + 1)));
        port.say(prompt, line);
    }

    /** 最后一帧实际送出之后调用。仅得到 PCM、句子已排队或半句被打断都不是回执。 */
    public void delivered(long id) {
        if (ended || id == 0 || id != prompt) return;
        event("delivered", scene, id, confirming == 0 ? "" : "confirmation");
        prompt = 0;
        confirmed = confirming;
        confirming = 0;
        switch (node.kind()) {
            case END -> finish("end_call");
            case SAY -> enter(node.afterSent(), "after_sent", id, Map.of());
            case MENU, COLLECT, BOOKING -> listen(false);
            default -> { }
        }
    }

    public void interrupted(long id) {
        if (ended || id == 0 || id != prompt) return;
        prompt = 0;
        confirming = 0;
        confirmed = 0;
        event("prompt_revoked", scene, id, "interrupted");
        listen(false);
    }

    /** 输入总时限只在开始一轮时设定，按下一位不会延长总时限。 */
    private void listen(boolean gap) {
        long now = port.nowMillis();
        if (deadline == 0) deadline = now + (node.timeoutMs() == 0 ? 15000 : node.timeoutMs());
        long delay = deadline - now;
        if (gap) delay = Math.min(delay, node.gapMs());
        timer = ++serial;
        port.timer(timer, Math.max(1, delay));
    }

    public void timeout(long id) {
        if (ended || id == 0 || id != timer) return;
        event("timeout", scene, id, port.nowMillis() >= deadline ? "total" : "inter_digit");
        timer = 0;
        if (paused) { finish("no_input"); return; }
        if (node.kind() == Kind.END) finish("end_call");
        else if (node.kind() == Kind.SAY) enter(book.initial(), "prompt_abandoned", id, Map.of());
        else retry("no_input");
    }

    private void retry(String reason) {
        paused = false;
        invalidate();
        if (digits!=null) digits.reset();
        deadline = 0;
        confirmed = 0;
        failures++;
        event("retry", scene, 0, reason);
        if (++retries > node.retries() || failures >= MAX_FAILURES) {
            if (node.target("exhausted") == null || failures >= MAX_FAILURES) finish("no_input");
            else go("exhausted");
            return;
        }
        if (node.kind() == Kind.BOOKING && !booking.facts().values().isEmpty()) {
            askBooking("");
        } else say(node.retrySay().isEmpty() ? node.say() : node.retrySay(), 0);
    }

    private boolean suspended;

    /** 人工控制切走播报权。坐席作业自行处理接管和回切，写操作仍以实际回执为准。 */
    public void suspendControl() {
        if (!available() || node.kind()==Kind.TRANSFER) return;
        suspended=true;
        invalidate();
        confirmed=confirming=deadline=0;
        if (digits!=null) digits.reset();
        event("control_suspended",scene,0,"");
    }

    public void resumeControl() {
        if (!suspended || ended) return;
        suspended=false;
        event("control_resumed",scene,0,"");
        if (action!=0) return;
        if (node.kind()==Kind.BOOKING && !booking.facts().values().isEmpty()) askBooking("");
        else if (!node.say().isBlank()) say(node.say(),0);
    }

    private boolean available() { return !suspended && !ended && node != null && node.kind() != Kind.SERVICE; }

    public void key(String key) {
        if (!available() || key == null || !key.matches("[0-9*#]")) return;
        paused = false;
        if (key.equals("*") && (node.kind()!=Kind.COLLECT || !node.rule().starClears())) { cancel(); return; }
        if (node.kind() == Kind.MENU) {
            if (node.target("key_" + key) == null) retry("invalid_key");
            else { failures = 0; go("key_" + key); }
        } else if (node.kind() == Kind.COLLECT && node.accept().contains("keypad")) {
            var input=digits.key(key);
            switch (input.state()) {
                case IGNORE -> { }
                case MORE -> { invalidate(); listen(true); }
                case CLEAR -> { invalidate(); listen(false); event("cleared",scene,0,"keypad"); }
                case BACK -> cancel();
                case COMPLETE, INVALID -> received(input.value(),"keypad");
            }
        } else if (node.kind() == Kind.BOOKING) {
            retry("speech_required");
        }
    }

    private String human() {
        String local = node.target("intent_human");
        return local == null ? book.scene(book.initial()).target("intent_human") : local;
    }

    /** atOnset 在语音窗口开启时取得，防止半句抢答等到识别定稿后变成有效确认。 */
    public void speech(String utterance, long atOnset) {
        if (!available()) return;
        String text = FlowInput.compact(utterance);
        if (text.matches("(?:请)?(?:先)?(?:停|停一下|等一下|等等|别说了|暂停|稍等)")) { pause(); return; }
        if (FlowInput.cancel(text)) { cancel(); return; }
        if (paused && text.matches("(?:好[了的]?)?(?:继续|接着说|继续说|你说)")) {
            paused = false;
            if (node.kind() == Kind.BOOKING && !booking.facts().values().isEmpty()) askBooking("");
            else say(node.say(), 0);
            return;
        }
        paused = false;
        if (node.kind() == Kind.TRANSFER) return;
        if (node.kind() == Kind.SUBMIT) {
            if (FlowInput.confirm(text)) event("duplicate_blocked", scene, submitted, transaction);
            else alreadySent();
            return;
        }
        String intent = FlowInput.intent(text);
        if (intent.equals("intent_human") && human() != null) {
            enter(human(), intent, action, Map.of());
            return;
        }
        switch (node.kind()) {
            case MENU -> {
                if (node.target(intent) != null) { failures = 0; go(intent); }
                else if (node.target("intent_booking") != null
                        && text.matches("(?:请|麻烦|帮我|我要|我想|要|我想要){0,3}(?:预约|订位|订座|预订).+")) {
                    enter(node.target("intent_booking"), "intent_booking", 0, Map.of(), utterance);
                } else retry("unknown_intent");
            }
            case COLLECT -> {
                if (FlowInput.restart(text)) { enter(scene, "restart", 0, Map.of()); return; }
                if (!digits.isEmpty()) {
                    event("input_ignored", scene, 0, "keypad_in_progress");
                    return;
                }
                if (node.accept().contains("spoken_digits")) received(FlowInput.digits(text), "spoken_digits");
                else retry("keypad_required");
            }
            case LOOKUP, SAY -> {
                if (collector != null && (FlowInput.restart(text) || intent.equals("intent_query_order"))) {
                    event("revoked", collector, action, "corrected");
                    enter(collector, "restart", action, Map.of());
                } else if (node.kind() == Kind.SAY) enter(book.initial(), "interruption", 0, Map.of());
            }
            case BOOKING -> edit(utterance, text, atOnset);
            case END -> finish("end_call");
            default -> { }
        }
    }

    private void received(String value, String channel) {
        var rule=node.rule();
        event("digit_count",scene,value.length(),channel);
        if (!rule.valid(value)) { retry("invalid_digits"); return; }
        String target=rule.field().equals("extension") ? node.target("match_"+value) : node.target("valid");
        if (target==null) { retry("unknown_extension"); return; }
        failures = 0;
        event("collected", scene, 0, channel);
        enter(target,"valid",action,rule.field().equals("order_suffix")?Map.of("order_suffix",value):Map.of());
    }

    private void edit(String utterance, String text, long atOnset) {
        var before = booking.facts();
        if (FlowInput.confirm(text) && !utterance.matches("(?s).*[?？].*")) {
            if (confirmed != 0 && atOnset == confirmed && confirmed == before.revision() && before.complete()) {
                event("confirmation_accepted", scene, confirmed, "");
                go("confirmed", before.values());
            } else {
                event("confirmation_denied", scene, 0, "incomplete_or_stale");
                askBooking("请先听完核对内容。");
            }
            return;
        }
        var result = booking.apply(utterance);
        if (result.cancelled()) { cancel(); return; }
        if (!result.changed()) { retry("no_edit"); return; }
        retries = failures = 0;
        event("conditions_changed", scene, result.revision(), "");
        askBooking("");
    }

    private void askBooking(String preface) {
        deadline = 0;
        var facts = booking.facts();
        say(preface + facts.question(), facts.complete() ? facts.revision() : 0);
    }

    /** “停一下”只撤销发言和当前结果的播放资格，不能清除预约事实或把已送出的业务说成取消。 */
    public void pause() {
        if (!available() || node.kind() == Kind.TRANSFER) return;
        invalidate();
        String target = switch (node.kind()) {
            case LOOKUP -> collector;
            case SAY, SUBMIT, END -> book.initial();
            default -> scene;
        };
        event("paused", target, action, "");
        scene = target;
        node = book.scene(target);
        action = deadline = confirmed = 0;
        if (digits!=null) digits.reset();
        paused = true;
        listen(false);
    }

    private void alreadySent() {
        event("withdrawal_too_late", scene, submitted, transaction);
        enter(book.initial(), "awaiting_receipt", submitted, Map.of());
    }

    public void cancel() {
        if (!available()) return;
        if (node.kind() == Kind.TRANSFER) { port.cancelSeat(seat); return; }
        if (node.kind() == Kind.SUBMIT) { alreadySent(); return; }
        if (node.kind() == Kind.BOOKING) booking.clear();
        if (action != 0) event("revoked", scene, action, "cancelled");
        if (node.target("cancelled") != null) go("cancelled");
        else enter(book.initial(), "cancelled", 0, Map.of());
    }

    /** 写回执先更新事实，再独立判断是否仍有资格播报。旧查询只有诊断权。 */
    public void result(long token, String outcome, String reason) {
        if (token == 0) return;
        if (token == submitted && Set.of("unknown", "submitted").contains(transaction)
                && Set.of("accepted", "rejected", "unknown", "unavailable").contains(outcome)) {
            transaction = outcome;
            event("transaction", scene, token, outcome);
        }
        if (ended || action != token) {
            event("late_result", scene, token, outcome);
            return;
        }
        if (node.kind() == Kind.LOOKUP || node.kind() == Kind.SUBMIT) {
            event("adapter", scene, token, reason);
            event("result", scene, token, outcome);
            if (outcome.equals("missing") || outcome.equals("unavailable")) failures++;
            go(node.target(outcome) != null ? outcome : node.kind() == Kind.SUBMIT ? "unknown" : "unavailable");
        }
    }

    public void seat(long token, String state, String detail) {
        if (ended || token == 0 || token != seat) return;
        event("seat_" + state, scene, token, detail);
        if (inService()) {
            if (state.equals("returned_to_ai")) {
                seat = 0;
                returning = true;
                go("returned_to_ai");
            }
        } else if (node.kind() == Kind.TRANSFER && !state.equals("queued") && !state.equals("answering")) {
            if (!state.equals("bridged")) seat = 0;
            go(node.target(state) == null ? "unavailable" : state);
        }
    }

    private void finish(String reason) {
        if (ended) return;
        ended = true;
        invalidate();
        event("finished", scene, 0, reason);
        port.hangup();
    }
}
