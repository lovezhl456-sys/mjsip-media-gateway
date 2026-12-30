package com.remond.speechgateway.provider.atd.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;

/** 将本通的逐拍解码标签转换成业务事件。模型不能直接命令 Java 开轮或提交。 */
public final class DetectorEvents {
    private static final Set<String> VOICED=Set.of("speak","taken","resumed","backchannel");
    private static final Set<String> OTHER=Set.of("silent","eager","third_party","turn_end");
    private long expected, onset = -1, recent = -1, previousEnd;
    private int quiet;
    private boolean open, pending;

    public ObjectNode accept(JsonNode source) {
        return accept(source,0);
    }

    public ObjectNode accept(JsonNode source,long consumed) {
        long end=source.path("end_ms").asLong(-1);
        String token=source.path("token").asText("");
        if (!(source instanceof ObjectNode tick) || !source.path("playing").isBoolean()
                || !source.path("k").isIntegralNumber() || source.path("k").asLong()!=expected
                || !source.path("end_ms").isIntegralNumber() || end!=(expected+1)*320
                || !(VOICED.contains(token) || OTHER.contains(token))) {
            throw new IllegalStateException("判轮推理帧无效");
        }
        expected++;
        var events=tick.putArray("events");
        // 识别侧可能抢先完成该段。仍逐帧验证真实序号，但不能用旧起声与晚到的结束重开一轮。
        if (consumed>previousEnd) {
            previousEnd=consumed;
            recent=onset=-1;
            pending=open=false;
            quiet=0;
        }
        if (end<=previousEnd) return tick;
        if (VOICED.contains(token)) {
            if (onset<0) onset=end-320;
            recent=onset;
            quiet=0;
        } else { onset=-1; quiet++; }
        boolean takes="taken".equals(token) || "backchannel".equals(token) && !tick.path("playing").asBoolean();
        boolean recovered=recent>=0 && ("eager".equals(token) || "resumed".equals(token) || "turn_end".equals(token));
        if (!open && (takes || recovered)) {
            events.addObject().put("type","turn_start").put("start_ms",Math.max(previousEnd,recent));
            open=true;
        }
        if (open) {
            if ("eager".equals(token) && !pending) {
                pending=true;
                events.addObject().put("type","eager");
            } else if ("resumed".equals(token) && pending) {
                pending=false;
                events.addObject().put("type","resumed");
            } else if ("turn_end".equals(token) || !pending && quiet>=6) {
                String trigger = !"turn_end".equals(token) ? "timeout" : switch (tick.path("rule").asText()) {
                    case "eager_confirm_turn_end" -> "derived";
                    case "silence_timeout_turn_end" -> "timeout";
                    default -> "model";
                };
                events.addObject().put("type","turn_end").put("trigger",trigger);
                previousEnd=end;
                pending=open=false;
                recent=onset=-1;
                quiet=0;
            }
        }
        if (tick.hasNonNull("context_reset")) {
            if (!open) recent=-1;
            events.addObject().put("type","context_reset");
        }
        return tick;
    }
}
