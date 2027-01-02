package com.remond.speechgateway.media.signal;

import static org.junit.jupiter.api.Assertions.*;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

class FrameCostTest {
    @Test void percentilesNeverHidePeaksOrTurnEqualityIntoOverrun() {
        var stats=new FrameCost();
        var fields=new HashMap<String,Long>();
        stats.snapshot(fields,"read");
        assertTrue(fields.isEmpty());
        for(int i=0;i<95;i++) stats.elapsed(16_000L);
        for(int i=0;i<4;i++) stats.elapsed(20_000_000L);
        stats.elapsed(21_000_001L);
        stats.snapshot(fields,"read");
        assertEquals(100,fields.get("readCount"));
        assertEquals(17,fields.get("readP95Us"));
        assertTrue(fields.get("readP99Us")>=20000 && fields.get("readP99Us")<21001);
        assertEquals(21001,fields.get("readPeakUs"));
        assertEquals(1,fields.get("readOver20Ms"));
    }
}
