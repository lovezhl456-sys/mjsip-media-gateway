package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModelTraceTest {
    private static final String HOST="127.0.0.1";
    private static final String PIN="a".repeat(64);

    private ObjectNode timing() {
        return new ObjectMapper().createObjectNode().put("draft",1).put("queue_us",61)
                .put("reserve_us",900).put("http_at_us",1000).put("first_at_us",61000)
                .put("settle_us",550).put("warm",1).put("warm_us",7000).put("reused",0);
    }

    @Test void onlyBoundLoopbackMonitorPrintsTheNumericalContract() throws Exception {
        var result=new CompletableFuture<String>();
        var out=new PrintStream(new ByteArrayOutputStream()) {
            @Override public void println(String value) { result.complete(value); }
        };
        var data=ModelTrace.read(timing());
        assertNotNull(data);
        PhoneEvidence.select("",HOST,HOST,HOST,out,()->5L).modelTiming(12,4,data);
        assertFalse(result.isDone());
        var local=PhoneEvidence.select(PIN,HOST,HOST,HOST,out,()->7L);
        local.modelTiming(10,250,data);
        var line=result.get(2,TimeUnit.SECONDS);
        assertTrue(line.matches("ATD_TIMING [0-9a-f-]{36} 7 model 10 0 250 draft=1 warm=1 warm_us=7000 "
                +"queue_us=61 reserve_us=900 http_at_us=1000 first_at_us=61000 settle_us=550 reused=0"));
        assertFalse(line.contains(PIN));
    }

    @Test void rejectUnknownFieldsUnboundedValuesAndImpossibleOrdering() {
        assertNull(ModelTrace.read(timing().put("payload","private")));
        assertNull(ModelTrace.read(timing().put("draft",2)));
        assertNull(ModelTrace.read(timing().put("reused",2)));
        assertNull(ModelTrace.read(timing().put("warm",0)));
        assertNull(ModelTrace.read(timing().put("warm_us",-1)));
        assertNull(ModelTrace.read(timing().put("queue_us",600_000_001)));
        assertNull(ModelTrace.read(timing().put("settle_us",0.2)));
        assertNull(ModelTrace.read(timing().put("http_at_us",59)));
        assertNull(ModelTrace.read(timing().put("first_at_us",200)));
        var beforeSend=timing();
        beforeSend.remove("http_at_us");
        assertNull(ModelTrace.read(beforeSend));
        beforeSend.remove(java.util.List.of("first_at_us","reused","settle_us"));
        assertNotNull(ModelTrace.read(beforeSend));
    }
}
