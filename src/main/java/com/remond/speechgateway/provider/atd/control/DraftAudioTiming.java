package com.remond.speechgateway.provider.atd.control;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 只在开启观测的起草轮创建。时刻均从本轮起草开始算起，不保留文字或音频。 */
final class DraftAudioTiming {
    private final long origin=System.nanoTime();
    private final Map<String,Long> times=new LinkedHashMap<>();
    private long started=-1;
    private String pending;
    private boolean reported;

    private long micros() { return TimeUnit.NANOSECONDS.toMicros(System.nanoTime()-origin); }

    void authorized() { times.put("authorized_at_us",micros()); }
    void modelFinished() { times.put("final_at_us",micros()); }
    void queued() { times.put("queued_at_us",micros()); }
    void finished() { times.put("finished_at_us",micros()); }

    // 仅 started 来自设备线程。与正式分句到达的瞬间互斥，避免排队和执行交界处误分类。
    synchronized void started() { started=micros(); }

    synchronized void joining() {
        times.put("decision_at_us",micros());
        pending=started<0 ? "queued" : "running";
    }

    void joined(VoiceEvents events,long id) { report(events,id,pending); }

    synchronized void report(VoiceEvents events,long id,String reason) {
        if (reported) return;
        reported=true;
        times.putIfAbsent("decision_at_us",micros());
        if (started>=0) times.put("started_at_us",started);
        events.send(Map.of("type","draft.audio","id",id,"reason",reason,"timing",Map.copyOf(times)));
    }
}
