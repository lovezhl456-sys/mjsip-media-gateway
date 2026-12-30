package com.remond.speechgateway.provider.openai;

import com.remond.speechgateway.provider.SpeechBackend.LiveProbeEvent;
import java.util.ArrayDeque;
import java.util.List;

/** Call-scoped evidence for local browser probes. Contains event metadata only. */
final class LiveProbeTrace {
    private static final int LIMIT = 64;
    private final ArrayDeque<LiveProbeEvent> events = new ArrayDeque<>();
    private long sequence;

    synchronized long add(String kind, String delegationId) {
        if (events.size() == LIMIT) {
            events.removeFirst();
        }
        events.addLast(new LiveProbeEvent(++sequence, kind, delegationId, System.currentTimeMillis()));
        return sequence;
    }

    synchronized List<LiveProbeEvent> snapshot() {
        return List.copyOf(events);
    }
}
