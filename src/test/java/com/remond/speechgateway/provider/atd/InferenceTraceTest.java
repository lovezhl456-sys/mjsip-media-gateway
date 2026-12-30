package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class InferenceTraceTest {
    @Test void numericStageOnlyAndNoDoubleCounting() throws Exception {
        var json=new ObjectMapper().createObjectNode();
        for (String key:"task start_ms audio_ms wait_us queue_us run_us return_us total_us synthesis_us cut_us encode_us syntheses fallback revision source mark final".split(" "))
            json.put(key,0);
        json.put("task",2).put("source",1).put("final",1).put("mark",0xffffffffffffL);
        json.put("wait_us",961000).put("total_us",961000);
        assertEquals(961000L,InferenceTrace.fields(json,true).get("wait_us"));
        assertTrue(InferenceTrace.fields(json,false).isEmpty());
        assertTrue(InferenceTrace.fields(json.put("queue_us",450),true).isEmpty());
        assertTrue(InferenceTrace.fields(json.put("queue_us",0).put("text","private"),true).isEmpty());
        json.remove("text");
        assertTrue(InferenceTrace.fields(json.put("wait_us",-1),true).isEmpty());
    }
}
