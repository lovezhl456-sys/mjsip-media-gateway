package com.remond.speechgateway.playbook;

import java.util.Map;

/** 所有回调都回到同一通话的事件线程。端口实现不得等待推理、业务或坐席。 */
public interface FlowPort {
    enum Action { LOOKUP, SUBMIT, TRANSFER }
    record Request(long token, Action action, Map<String, String> fields) {
        public Request { fields = Map.copyOf(fields); }
        @Override public String toString() { return action + "#" + token; }
    }
    record Event(long sequence, String scene, String event, String target, long reference, String detail, long atMs) {}

    long nowMillis();
    void say(long prompt, String text);
    void cancelAudio(long prompt);
    void timer(long token, long delayMs);
    void request(Request request);
    void cancelSeat(long token);
    void trace(Event event);
    void hangup();
}
