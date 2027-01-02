package com.remond.speechgateway.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CallJournalTest {
    @Test void explicitlyLocalDailyJavaOnly(){
        var env=new HashMap<>(Map.of("MJSIP_ATD_DIAGNOSTICS","on","MJSIP_ATD_CONTROL","java",
                "MJSIP_ATD_DB_PROFILE","mjsip_daily_gpt","HTTP_BIND_IP","127.0.0.1",
                "SIP_BIND_IP","127.0.0.1","RTP_BIND_IP","127.0.0.1"));
        assertTrue(CallJournal.permitted(env));
        for(String key:new ArrayList<>(env.keySet())) {
            var copy=new HashMap<>(env);
            copy.remove(key);
            assertFalse(CallJournal.permitted(copy),key);
        }
        env.put("MJSIP_ATD_TEST_PIN","test");
        assertFalse(CallJournal.permitted(env));
        env.remove("MJSIP_ATD_TEST_PIN");
        env.put("SIP_BIND_IP","0.0.0.0");
        assertFalse(CallJournal.permitted(env));
        var disabled=CallJournal.disabled();
        disabled.event("failed",1,0,"ignored",Map.of());
        disabled.finish("failed");
        assertTrue(disabled.snapshot().isEmpty());
    }

    @Test void sameSiteLoopbackHeaderIsRequired() {
        MockHttpServletRequest r=new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");r.setServerName("127.0.0.1");
        assertFalse(DiagnosticController.local(r));
        r.addHeader("X-Voice-Console","1");
        assertTrue(DiagnosticController.local(r));
        r.addHeader("Sec-Fetch-Site","cross-site");
        assertFalse(DiagnosticController.local(r));
        r.removeHeader("Sec-Fetch-Site");r.addHeader("Sec-Fetch-Site","same-origin");
        r.addHeader("Origin","http://example.org");
        assertFalse(DiagnosticController.local(r));
        r.removeHeader("Origin");r.addHeader("Origin","http://127.0.0.1:8080");
        assertTrue(DiagnosticController.local(r));
        r.setServerName("example.org");assertFalse(DiagnosticController.local(r));
        r.setServerName("127.0.0.1");r.setRemoteAddr("192.0.2.1");
        assertFalse(DiagnosticController.local(r));
    }

    @Test void preservesOneWholeMediaSnapshotWithoutIncreasingOtherLimits() {
        var call = CallJournal.inMemory();
        var fields = new HashMap<String,Long>();
        try (var engine = com.remond.speechgateway.media.engine.PacketEngine.narrow(0, 20)) {
            fields.putAll(engine.metrics());
        }
        fields.put("outputSamples", 400L);
        fields.put("nearFullScale", 5L);
        call.event("audio_quality", 0, -1, "", fields);
        call.event("media_summary", 0, -1, "", fields);
        var events = new ObjectMapper().valueToTree(call.snapshot().get("events"));
        assertEquals(fields.size(), events.get(0).get("data").size());
        assertEquals(32, events.get(1).get("data").size());
    }

    @Test void textAndFieldsAreLimitedAndSanitized() throws Exception {
        var call=CallJournal.inMemory();
        String ledger=UUID.randomUUID().toString();
        call.ledger("untrusted");call.ledger(ledger);call.ledger(UUID.randomUUID().toString());
        call.model("gpt-example");call.model("invalid <name>");
        call.event("asr_partial",1,120,"raw",Map.of("arbitrary","sensitive","stage","safe","bad",Double.NaN));
        call.event("commit",1,300,"手机号是13812345678",Map.of());
        call.event("sentence_sent",1,-1,"test@example.com 一二三四五六七八九 https://example.org/a",null);
        call.event("last_voice",1,411,null,Map.of("lagMs",999999));
        call.event("illegal name",1,0,"leak",null);
        call.event("failed",1,420,null,Map.of("reason","reply_timeout"));
        call.finish("closed");
        var result=call.snapshot();
        call.finish("ok");
        call.event("commit",2,-1,"late",null);
        assertEquals(result,call.snapshot());
        assertEquals(ledger,result.get("ledgerId"));
        assertEquals("gpt-example",result.get("model"));
        assertEquals("failed",result.get("status"));
        var node=new ObjectMapper().valueToTree(result.get("events"));
        assertEquals(6,node.size());
        long prior=-1;
        for(var event:node){assertTrue(event.path("at").asLong()>=prior);prior=event.path("at").asLong();}
        assertEquals(0,node.get(3).at("/data/speechEndAt").asLong(-1));
        assertEquals("safe",node.get(0).at("/data/stage").asText());
        String saved=node.toString();
        for (String excluded:List.of("raw","sensitive","138","一二三","example","leak","late","NaN"))
            assertFalse(saved.contains(excluded),excluded);
        assertEquals("〔敏感内容已隐藏〕",DiagnosticText.excerpt("密码 abc"));
        assertTrue(DiagnosticText.excerpt("短".repeat(550)).length()<=481);
    }

    @Test void excessEventsPreserveCommitAndEnd(){
        var call=CallJournal.inMemory();
        for(int i=0;i<2600;i++)call.event("asr_partial",1,i,null,Map.of());
        call.event("commit",1,4000,"问题",Map.of());call.finish("closed");
        var snapshot=call.snapshot();
        assertTrue((int)snapshot.get("dropped")>0);
        var events=(List<?>)snapshot.get("events");
        assertTrue(events.size()<=2048);
        assertEquals("close",((Map<?,?>)events.get(events.size()-1)).get("kind"));
        assertEquals("commit",((Map<?,?>)events.get(events.size()-2)).get("kind"));
    }

    @Test void historyFailuresRetryOnlyCompleteCalls(){
        var registry=new Registry(1);
        var call=CallJournal.inMemory();
        assertTrue(registry.offer(call));
        assertFalse(registry.offer(CallJournal.inMemory()));
        registry.flush(row->fail("still live"));
        call.finish("closed");
        registry.flush(row->{throw new IllegalStateException();});
        assertTrue(registry.unavailable());
        assertEquals(0,registry.saved());
        assertEquals(1,registry.pending().size());
        var written=new ArrayList<>();
        registry.flush(written::add);
        assertEquals(List.of(call.snapshot()),written);
        assertFalse(registry.unavailable());
        assertEquals(1,registry.saved());
        assertTrue(registry.pending().isEmpty());
        assertTrue(registry.offer(call));
        assertTrue(registry.offer(CallJournal.inMemory()));
        assertEquals(2,registry.missed());
        assertTrue(registry.find(call.id()).isEmpty());
    }
}
