package com.remond.speechgateway.provider.atd.ack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CueTimingTest {
    @TempDir Path root;

    @Test void explicitThresholdCountsOnlyActualQuietTime() throws Exception {
        var timing=CueTiming.load(Map.of(CueTiming.SETTING,"800"));
        assertEquals(800,timing.delay(-5));
        assertEquals(650,timing.delay(150));
        assertEquals(450,timing.delay(900));
        assertEquals(450,timing.delay(Long.MAX_VALUE));
        var fallback=CueTiming.load(Map.of());
        assertEquals(3200,fallback.afterMs());
        assertEquals(2150,fallback.delay(1050));
        assertEquals(680,fallback.delay(2520));
        assertEquals(450,fallback.delay(2800));
        for (String text:List.of("","0","-2","800.5","800ms","+1","0999","18001","1\n2","2147483648"))
            assertThrows(IllegalArgumentException.class,()->CueTiming.load(Map.of(CueTiming.SETTING,text)));
    }

    @Test void managedChangesTakeEffectOnNextCallAndOnlyReadOneLocalNumber() throws Exception {
        Path file=root.resolve("ack-after-ms");
        var env=Map.of(CueTiming.MANAGED_FILE,file.toString());
        assertEquals(CueTiming.DEFAULT_MS,CueTiming.load(env).afterMs());
        Files.writeString(file,"800\n");
        var active=CueTiming.load(env);
        Files.writeString(file,"2600\n");
        assertEquals(2600,CueTiming.load(env).afterMs());
        assertEquals(800,active.afterMs());
        assertThrows(IOException.class,()->CueTiming.load(Map.of(CueTiming.MANAGED_FILE,file.toString(),CueTiming.SETTING,"800")));
        assertThrows(IOException.class,()->CueTiming.load(Map.of(CueTiming.MANAGED_FILE,"relative")));
        Path link=Files.createSymbolicLink(root.resolve("alias"),file);
        assertThrows(IOException.class,()->CueTiming.load(Map.of(CueTiming.MANAGED_FILE,link.toString())));
        Files.writeString(file,"800\n900\n");
        assertThrows(IllegalArgumentException.class,()->CueTiming.load(env));
        Files.writeString(file,"1".repeat(30));
        assertThrows(IOException.class,()->CueTiming.load(env));
    }
}
