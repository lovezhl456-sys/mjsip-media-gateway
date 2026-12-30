package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 文字模型观测只允许固定的阶段、状态和相对时间。包含额外数据的整行直接舍弃。 */
final class ModelTrace {
    private static final List<String> KEYS=List.of("draft","warm","warm_us","queue_us","reserve_us",
            "requestNo","http_at_us","first_at_us","settle_us","reused","upstream_reused");
    final Map<String,Long> fields;

    private ModelTrace(Map<String,Long> fields) { this.fields=Collections.unmodifiableMap(fields); }

    static ModelTrace read(JsonNode node) {
        if (node==null || !node.isObject() || node.size()>KEYS.size()) return null;
        var values=new LinkedHashMap<String,Long>();
        for (String key:KEYS) {
            var value=node.get(key);
            if (value==null) continue;
            long max=switch (key) {
                case "draft", "reused", "upstream_reused" -> 1;
                case "warm" -> 2;
                default -> 600_000_000;
            };
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue()<0
                    || value.longValue()>max) return null;
            values.put(key,value.longValue());
        }
        if (values.size()!=node.size() || !values.containsKey("draft") || !values.containsKey("warm")
                || !values.containsKey("queue_us") || (values.get("warm")!=0)!=values.containsKey("warm_us")
                || (values.containsKey("reused") || values.containsKey("upstream_reused")) && !values.containsKey("http_at_us")
                || values.containsKey("settle_us") && !values.containsKey("reserve_us")) return null;
        long sent=values.getOrDefault("http_at_us",values.get("queue_us"));
        if (sent<values.get("queue_us") || values.getOrDefault("first_at_us",sent)<sent) return null;
        return new ModelTrace(values);
    }
}
