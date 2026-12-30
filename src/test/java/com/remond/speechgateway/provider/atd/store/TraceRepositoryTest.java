package com.remond.speechgateway.provider.atd.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TraceRepositoryTest {
    private final ObjectMapper json=new ObjectMapper();
    private final TraceRepository offline=new TraceRepository(json,()->{
        throw new AssertionError("Validation should precede connection acquisition");
    });

    private static Map<String,Object> sample() {
        return new LinkedHashMap<>(Map.of("id",UUID.randomUUID().toString(),"source","daily",
                "status","closed","startedAt",1_800_000_000_000L,"events",List.of()));
    }

    @Test void rejectInvalidKeysAndPageBoundsBeforeOpeningTheDatabase() {
        assertTrue(offline.find(null).isEmpty());
        for (String key:List.of("","ledger-","external@phone","' OR 1=1 --","ledger-"+"0".repeat(100))) {
            assertTrue(offline.find(key).isEmpty());
            var call=sample();
            call.put("ledgerId",key);
            assertThrows(IllegalArgumentException.class,()->offline.save(call));
            call.remove("ledgerId");
            call.put("id",key);
            assertThrows(IllegalArgumentException.class,()->offline.save(call));
        }
        for (int limit:List.of(-1,0,51,Integer.MAX_VALUE))
            assertThrows(IllegalArgumentException.class,()->offline.recent(limit,0));
        assertThrows(IllegalArgumentException.class,()->offline.recent(20,-1));
    }

    @Test void rejectOversizedUtf8AndNonTelephoneSources() {
        var call=sample();
        call.put("events",Collections.nCopies(4097,Map.of()));
        assertThrows(IllegalArgumentException.class,()->offline.save(call));
        call.put("events",List.of(Map.of("kind","commit","turn",1,"at",1,"text","测".repeat(350_000))));
        assertThrows(IllegalArgumentException.class,()->offline.save(call));
        call.put("events",List.of());
        for (String source:List.of("ledger","archive","eval","")) {
            call.put("source",source);
            assertThrows(IllegalArgumentException.class,()->offline.save(call));
        }
    }

    @Test void userDataIsBoundAndNoSnapshotCanFabricateBilling() throws Exception {
        var call=sample();
        var text="测'试; -- 语音";
        call.put("events",List.of(Map.of("kind","commit","turn",1,"at",1,"text",text)));
        call.put("billing",Map.of("actualUsd",99));
        var c=mock(Connection.class);
        var p=mock(PreparedStatement.class);
        when(c.prepareStatement(anyString())).thenReturn(p);
        new TraceRepository(json,()->c).save(call);
        var sql=ArgumentCaptor.forClass(String.class);
        verify(c).prepareStatement(sql.capture());
        assertFalse(sql.getValue().contains(text));
        verify(p).setString(2,(String)call.get("id"));
        var payload=ArgumentCaptor.forClass(String.class);
        verify(p).setString(eq(4),payload.capture());
        var saved=json.readTree(payload.getValue());
        assertFalse(saved.has("billing"));
        assertTrue(call.containsKey("billing"));
        assertEquals(text,saved.get("events").get(0).get("text").asText());
        verify(p).close();
        verify(c).close();
    }

    @Test void failedReadsReleaseTheirResourcesAndDoNotExposeSqlOrCredentials() throws Exception {
        var c=mock(Connection.class);
        var p=mock(PreparedStatement.class);
        when(c.prepareStatement(anyString())).thenReturn(p);
        when(p.executeQuery()).thenThrow(new SQLException("private test details"));
        var repo=new TraceRepository(json,()->c);
        var failure=assertThrows(StoreException.class,repo::count);
        assertEquals(StoreException.Reason.DATABASE,failure.reason());
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains("private"));
        verify(p).setQueryTimeout(3);
        verify(p).close();
        verify(c).close();
    }
}
