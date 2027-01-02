package com.remond.speechgateway.provider.atd.diagnostic;

import com.fasterxml.jackson.databind.JsonNode;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.provider.SpeechBackend;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 仅附着于接入层已经建立的单通记录。诊断不可用时不改变接听、授权、计费或取消。 */
public final class AtdTrace {
    public static final AtdTrace OFF=new AtdTrace(null);
    private static final Set<String> PREVIEW_TIMES=Set.of("queued_at_us","started_at_us","finished_at_us",
            "decision_at_us","final_at_us","authorized_at_us");
    private static final Set<String> PREVIEW_REASONS=Set.of("no_clause","queued","running","text_changed",
            "unauthorized","ready","failed","cancelled");
    private final CallJournal journal;
    private volatile boolean failed;
    private long voicePosition=-1, voiceNanos;

    private AtdTrace(CallJournal journal) { this.journal=journal; }

    private static void missed(String stage, RuntimeException error) {
        var count = io.micrometer.core.instrument.Metrics.counter("speech.gateway.diagnostics.missed", "stage", stage);
        count.increment();
        if (count.count() == 1) {
            org.slf4j.LoggerFactory.getLogger(AtdTrace.class).warn(
                    "stage={} diagnostics=unavailable failure={}", stage, error.getClass().getSimpleName());
        }
    }

    public static AtdTrace attach(SpeechBackend.Output output) {
        if (output instanceof SpeechBackend.TracedOutput traced) {
            try {
                var journal=traced.journal();
                if (journal!=null && journal.enabled()) return new AtdTrace(journal);
            } catch (RuntimeException unavailable) { missed("attach", unavailable); }
        }
        return OFF;
    }

    public boolean enabled() { return journal!=null; }

    public void policy(java.util.function.Supplier<com.remond.speechgateway.diagnostics.TurnProfile> snapshot) {
        if (enabled()) try { journal.policy(snapshot.get()); } catch (RuntimeException error) { missed("policy", error); }
    }

    public void ledger(String id) {
        if (enabled()) try { journal.ledger(id); } catch (RuntimeException error) { missed("ledger", error); }
    }

    public void model(String name) {
        if (enabled()) try { journal.model(name); } catch (RuntimeException error) { missed("model", error); }
    }

    public void event(String kind,long turn,long position,String text,Map<String,?> fields) {
        if (enabled()) try { journal.event(kind,turn,position,text,fields); }
        catch (RuntimeException error) { missed("event", error); }
    }

    public void mark(String kind,long turn,long position) {
        if (!enabled()) return;
        if ("last_voice".equals(kind)) {
            // 媒体位置不是墙钟。只使用真正标记为有声的同一上行帧，不用回调时刻代替。
            if (position!=voicePosition) return;
            long elapsed=System.nanoTime()-voiceNanos;
            if (elapsed>=0) event(kind,turn,position,"",Map.of("lagMs",TimeUnit.NANOSECONDS.toMillis(elapsed)));
            return;
        }
        event(kind,turn,position,"",Map.of());
    }

    public void voiced(long position,long nanos) {
        voicePosition=position;
        voiceNanos=nanos;
    }

    public void preview(long turn,long position,String reason,JsonNode timing) {
        if (!enabled() || !PREVIEW_REASONS.contains(reason) || !timing.isObject()
                || !timing.has("decision_at_us") || timing.size()>PREVIEW_TIMES.size()) return;
        var fields=new LinkedHashMap<String,Object>();
        fields.put("reason",reason);
        var entries=timing.fields();
        while (entries.hasNext()) {
            var entry=entries.next();
            var v=entry.getValue();
            if (!PREVIEW_TIMES.contains(entry.getKey()) || !v.isIntegralNumber() || !v.canConvertToLong()
                    || v.longValue()<0 || v.longValue()>600_000_000L) return;
            fields.put(entry.getKey(),v.longValue());
        }
        event("preview",turn,position,"",fields);
    }

    public void usage(JsonNode usage) {
        var cost=usage.path("usd");
        if (!enabled() || !cost.isNumber() || !Double.isFinite(cost.doubleValue()) || cost.doubleValue()<0) return;
        event("usage",usage.path("id").asLong(),-1,"",Map.of(
                "confirmed",usage.path("confirmed").asBoolean(),"draft",usage.path("draft").asBoolean(),
                "requestNo",usage.path("requestNo").asLong(),"usd",cost.decimalValue(),"input",usage.path("input").asLong(),"output",usage.path("output").asLong()));
    }

    public void failed(String reason,long owner,long position) {
        if (!enabled() || failed) return;
        failed=true;
        event("failed",owner,position,"",Map.of("reason",reason));
    }

    public void finish() {
        if (enabled()) try { journal.finish(failed?"failed":"closed"); } catch (RuntimeException error) { missed("finish", error); }
    }
}
