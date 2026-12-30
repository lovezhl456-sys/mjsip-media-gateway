package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 仅接收同一模型服务单调时钟上的间隔。可选观测数据不影响通话，拒绝文本字段。 */
final class InferenceTrace {
    private static final Set<String> BASE = Set.of("task","audio_ms","wait_us","queue_us","run_us",
            "return_us","total_us","synthesis_us","cut_us","encode_us","fallback","syntheses");
    private static final Set<String> READER = Set.of("start_ms","revision","source","mark","final");
    private static final Set<String> VOICE = Set.of("generation","context");

    static Map<String,Long> fields(JsonNode timing, boolean asr) {
        Set<String> extra = asr ? READER : VOICE;
        if (!timing.isObject() || timing.size()!=BASE.size()+extra.size()) return Map.of();
        var result = new LinkedHashMap<String,Long>();
        var fields = timing.fields();
        while (fields.hasNext()) {
            var next=fields.next();
            String key=next.getKey();
            JsonNode value=next.getValue();
            if ((!BASE.contains(key) && !extra.contains(key)) || !value.isIntegralNumber()
                    || !value.canConvertToLong() || value.longValue()<0
                    || value.longValue() > ("mark".equals(key) ? 0xffffffffffffL : 600_000_000L))
                return Map.of();
            result.put(key,value.longValue());
        }
        long rounding=result.get("total_us")-result.get("wait_us")-result.get("queue_us")
                -result.get("run_us")-result.get("return_us");
        if (rounding<0 || rounding>3 || result.get("task")<1 || result.get("fallback")>1
                || (asr && result.get("final")>1)) return Map.of();
        return Map.copyOf(result);
    }
    private InferenceTrace() {}
}
