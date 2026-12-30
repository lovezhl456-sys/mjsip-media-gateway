package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.LanguageModel;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 每个观测请求独立计时。*_at_us 从入队起算，其他 *_us 为单个阶段耗时。 */
final class RequestTiming {
    private final Map<String,Long> values=new LinkedHashMap<>();
    private final long queued=System.nanoTime();

    void start(boolean draft,int warm,long warmMicros) {
        elapsed("queue_us",queued);
        values.put("draft",draft ? 1L : 0L);
        values.put("warm",(long)warm);
        if (warm!=0) values.put("warm_us",warmMicros);
    }

    void elapsed(String key,long start) {
        values.put(key,TimeUnit.NANOSECONDS.toMicros(System.nanoTime()-start));
    }

    void identify(long number) { values.put("requestNo",number); }

    void first() {
        if (!values.containsKey("first_at_us")) elapsed("first_at_us",queued);
    }

    Map<String,Object> event(long id, LanguageModel.Call call) {
        var transport=call==null ? null : call.transportTiming();
        if (transport!=null) {
            values.put("http_at_us",TimeUnit.NANOSECONDS.toMicros(transport.submittedNanos()-queued));
            if (transport.upstreamReused()!=null) values.put("upstream_reused",transport.upstreamReused() ? 1L : 0L);
            if (transport.reused()!=null) values.put("reused",transport.reused() ? 1L : 0L);
        }
        return Map.of("type","model.timing","id",id,"timing",Map.copyOf(values));
    }
}
