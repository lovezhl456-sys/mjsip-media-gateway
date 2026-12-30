package com.remond.speechgateway.sip;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class BusinessEpochTest {
    @TempDir Path dir;

    @Test void newReadyFileNeverReconnectsAnOldCall() throws Exception {
        var marker=dir.resolve("direct-business.ready");
        var offline=new BusinessEpoch(marker);
        Files.writeString(marker,"1");
        assertTrue(offline.lost());
        var original=new BusinessEpoch(marker);
        assertEquals(1L,original.initial());
        Files.writeString(marker,"2");
        assertTrue(original.lost());
        var replacement=new BusinessEpoch(marker);
        assertFalse(replacement.lost());
        Files.writeString(marker,"1");
        assertTrue(original.lost());
        var fresh=new BusinessEpoch(marker);
        Files.delete(marker);
        assertTrue(fresh.lost());
    }

    @Test void invalidOrLinkedMarkersStayOffline() throws Exception {
        var file=dir.resolve("ready");
        for (String value:new String[]{"","-1","0","5","oops","12346"}) {
            Files.writeString(file,value);
            assertTrue(new BusinessEpoch(file).lost());
        }
        Files.writeString(file,"1");
        assertTrue(new BusinessEpoch(Files.createSymbolicLink(dir.resolve("alias"),file)).lost());
    }
}
