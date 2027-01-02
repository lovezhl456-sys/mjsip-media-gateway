package com.remond.speechgateway.config;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class BufferPolicyTest {
    @Test void accountsForTimestampSpanAndHeadroom() {
        assertEquals(20,BufferPolicy.resolve(null,0,50,"route").spanMs());
        assertEquals(4,BufferPolicy.resolve(null,null,50,"route").frames());
        assertEquals(20,BufferPolicy.resolve("local",null,50,"route").requestedMs());
        assertEquals(60,BufferPolicy.resolve("lan",null,20,"route").requestedMs());
        assertEquals(100,BufferPolicy.resolve("wan",null,20,"route").requestedMs());
        assertEquals(8,BufferPolicy.resolve("custom",140,20,"route").frames());
        assertThrows(IllegalArgumentException.class,()->BufferPolicy.resolve("wan",20,50,"route"));
        assertThrows(IllegalArgumentException.class,()->BufferPolicy.resolve("custom",141,50,"route"));
        assertThrows(IllegalArgumentException.class,()->BufferPolicy.resolve("other",null,50,"route"));
    }
}
