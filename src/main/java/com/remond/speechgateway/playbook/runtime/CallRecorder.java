package com.remond.speechgateway.playbook.runtime;

import com.remond.speechgateway.playbook.FlowPort.Event;
import com.remond.speechgateway.playbook.Playbook;
import com.remond.speechgateway.playbook.store.RunStore;
import java.util.ArrayList;
import java.util.UUID;

/** 与媒体分离，只在内存记录有限的动作元数据。 */
final class CallRecorder {
    private final String id = UUID.randomUUID().toString();
    private final long start = System.currentTimeMillis();
    private final String number;
    private final Playbook book;
    private final ArrayList<Event> events = new ArrayList<>();
    private String scene = "", reason = "hangup";
    private int dropped;

    CallRecorder(String number, Playbook book) {
        this.number = number;
        this.book = book;
    }

    String id() { return id; }

    synchronized void event(Event event) {
        scene = event.target();
        if (event.event().equals("finished")) reason = event.detail();
        if (events.size() < 1024) events.add(event);
        else dropped++;
    }

    synchronized RunStore.Report finish() {
        return new RunStore.Report(id, number, book.id(), book.version(), start, System.currentTimeMillis(),
                scene, reason, events, dropped);
    }
}
