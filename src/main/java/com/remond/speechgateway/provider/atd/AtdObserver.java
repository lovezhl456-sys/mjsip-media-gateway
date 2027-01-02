package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;

/** 只接收已经发生的事实。诊断与评测的实现均不持有通话控制器。 */
interface AtdObserver {
    record Daily(AtdTrace capture) implements AtdObserver {
        @Override public void trace(String kind,long position,long at,long owner) {
            if (!"sentence_sent".equals(kind)) capture.mark(kind,owner,position);
        }
        @Override public void timing(boolean asr,long id,long through,long at,Map<String,Long> fields) {
            capture.event(asr?"asr_timing":"tts_timing",id,through,"",fields);
        }
        @Override public void modelTiming(long id,long at,ModelTrace timing) {
            capture.event("model_timing",id,at,"",timing.fields);
        }
        @Override public void draftAudio(long id,long at,String reason,JsonNode timing) {
            capture.preview(id,at,reason,timing);
        }
        @Override public void cost(JsonNode usage) { capture.usage(usage); }
        @Override public void ready() { capture.mark("ready",0,0); }
    }

    default void trace(String kind, long position, long at, long owner) {}
    default void event(String kind, long id, String text) {}
    default void timing(boolean asr, long id, long through, long at, Map<String,Long> fields) {}
    default void modelTiming(long id,long at,ModelTrace timing) {}
    default void draftAudio(long id,long at,String reason,JsonNode timing) {}
    default void cost(JsonNode usage) {}
    default void resource(double physicalGiB) {}
    default void failed(String reason) {}
    default void ready() {}
    default String binding() { return ""; }
}
