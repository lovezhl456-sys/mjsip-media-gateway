package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PhoneEvidenceTest {
    private static final String LOCAL="127.0.0.1";
    @Test void defaultOffAndLoopbackOnly() {
        var data=new ByteArrayOutputStream();
        var out=new PrintStream(data);
        var mute=PhoneEvidence.select(null,null,null,null,out,()->44L);
        mute.trace("first_sent",3,4,5);
        mute.failed("debug");
        assertEquals("",mute.binding());
        assertEquals(0,data.size());
        assertThrows(IllegalArgumentException.class,()->PhoneEvidence.select("bad",LOCAL,LOCAL,LOCAL,out,System::nanoTime));
        assertThrows(IllegalArgumentException.class,()->PhoneEvidence.select("b".repeat(64),LOCAL,"0.0.0.0",LOCAL,out,System::nanoTime));
    }

    @Test void draftReasonAndRelativeClocksAreIsolatedAndRejectPrivateOrMalformedData() throws Exception {
        var first=new CompletableFuture<String>();
        var out=new PrintStream(new ByteArrayOutputStream()) {
            @Override public void println(String line) { first.complete(line); }
        };
        var data=new ObjectMapper().createObjectNode().put("decision_at_us",281_000).put("queued_at_us",600);
        PhoneEvidence.select("",LOCAL,LOCAL,LOCAL,out,()->9L).draftAudio(2,600,"queued",data);
        var m=PhoneEvidence.select("a".repeat(64),LOCAL,LOCAL,LOCAL,out,()->9L);
        m.draftAudio(2,600,"queued private",data);
        m.draftAudio(0,600,"ready",data);
        m.draftAudio(2,600,"ready",data.deepCopy().put("text","private"));
        m.draftAudio(2,600,"failed",data.deepCopy().put("started_at_us",-1));
        m.draftAudio(2,600,"failed",data.deepCopy().put("queued_at_us",600_000_001));
        m.draftAudio(2,600,"failed",data.deepCopy().put("decision_at_us",0.1));
        m.draftAudio(2,600,"failed",data.deepCopy().put("credential",3));
        m.draftAudio(2,600,"failed",data.objectNode());
        m.draftAudio(2,600,"queued",data);
        assertTrue(first.get(2,TimeUnit.SECONDS).matches("ATD_TIMING [0-9a-f-]{36} 9 draft_audio_queued 2 0 600 "
                +"decision_at_us=281000 queued_at_us=600"));
    }

    @Test void decisionMarkersRetainCoverageAndNeverExposeArbitraryReasons() {
        var buf=new ByteArrayOutputStream();
        var m=PhoneEvidence.select("b".repeat(64),LOCAL,LOCAL,LOCAL,new PrintStream(buf),()->50L);
        for (String kind:new String[]{"responsive_asr","responsive_atd","paired_question","asr_first","first_check",
                "first_blocked","first_unstable","first_ready","last_voice","eot_low","eot_guarded",
                "eot_unstable","eot_measured","end_voice_pending","end_voice_released","end_voice_resumed",
                "end_voice_timeout","tail_refresh","measurement_conflict"}) {
            m.trace(kind,80,130,7);
            assertTrue(buf.toString().contains("50 "+kind+" 7 80 130"));
        }
        m.trace("first_blocked_private",80,130,7);
        assertEquals(19,buf.toString().lines().count());
    }

    @Test void collectorSeesClockLagAndOnlyKnownFailureCodes() {
        var buf=new ByteArrayOutputStream();
        var monitor=PhoneEvidence.select("b".repeat(64),LOCAL,LOCAL,LOCAL,new PrintStream(buf),()->51L);
        monitor.trace("first_tick",320,2300,0);
        monitor.trace("detector_late",960,4320,1);
        monitor.failed("atd_stalled");
        monitor.failed("atd_stalled private");
        monitor.failed(null);
        String lines=buf.toString();
        assertTrue(lines.contains("51 first_tick 0 320 2300"));
        assertTrue(lines.contains("51 detector_late 1 960 4320"));
        assertEquals(3,lines.lines().filter(l->l.contains(" failed ")).count());
        assertEquals(1,lines.lines().filter(l->l.contains(" atd_stalled ")).count());
        assertFalse(lines.contains("private"));
    }

    @Test void terminalNoticesAndOnlyWhitelistedCallFailuresKeepTheSameProbeShape() {
        var data=new ByteArrayOutputStream();
        var m=PhoneEvidence.select("a".repeat(64),LOCAL,LOCAL,LOCAL,new PrintStream(data),()->41L);
        for (String mark:new String[]{"notice_requested","notice_first_sent","notice_done",
                "notice_failed","notice_timeout","notice_interrupted"}) m.trace(mark,3,4,2);
        m.failed("atd_model_auth");
        m.failed("atd_model_auth customer value");
        var lines=data.toString().lines().toList();
        assertEquals(9,lines.size());
        assertTrue(lines.stream().allMatch(line->line.matches("ATD_PROBE [a-f0-9-]+ 41 [a-z_]+ [0-9]+ [0-9]+ [0-9]+")));
        assertEquals(1,lines.stream().filter(line->line.endsWith("atd_model_auth 0 0 0")).count());
    }

    @Test void exposesOnlySafeSignalNamesAndNumericTimes() {
        var buf=new ByteArrayOutputStream();
        String pin="d".repeat(64);
        var m=PhoneEvidence.select(pin,LOCAL,LOCAL,LOCAL,new PrintStream(buf),()->29L);
        m.ready();
        m.event("original",1,"private text");
        m.event("done",1,"private text");
        m.trace("private",1,2,3);
        m.trace("queue_cleared",10,11,2);
        m.trace("synthesis_failed",12,13,3);
        assertTrue(buf.toString().contains("29 synthesis_failed 3 12 13"));
        m.cost(new ObjectMapper().createObjectNode().put("id",2).put("confirmed",true));
        m.failed("private reason");
        assertEquals(6,buf.toString().lines().count());
        assertTrue(buf.toString().contains("29 queue_cleared 2 10 11"));
        assertFalse(buf.toString().contains("private"));
        assertFalse(buf.toString().contains(pin));
    }
}
