package com.remond.speechgateway.provider.atd.store;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CredentialInputTest {
    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
    @Test void readsOneLineOnly() {
        var input=stream("synthetic\nuntouched");
        assertEquals("synthetic",CredentialInput.read(input));
        assertEquals(9,input.available());
        assertEquals("synthetic",CredentialInput.read(stream("synthetic")));
    }
    @Test void malformedOrMissingIsRejectedWithoutAnEcho() {
        for (var value:List.of("","\n","a b","\t","文","test\r\n","a".repeat(4097))) {
            var bad=assertThrows(StoreException.class,()->CredentialInput.read(stream(value)));
            assertEquals(StoreException.Reason.CONFIGURATION,bad.reason());
            assertEquals("ATD store CONFIGURATION",bad.getMessage());
        }
    }

    @Test void anUnfinishedPipeCannotKeepTheCallWaiting() throws Exception {
        assertEquals("synthetic",CredentialInput.readBounded(stream("synthetic\n"),1500));
        try (var pipe=new java.io.PipedInputStream(); var sender=new java.io.PipedOutputStream(pipe)) {
            sender.write('a');
            var bad=assertThrows(StoreException.class,()->CredentialInput.readBounded(pipe,100));
            assertEquals(StoreException.Reason.CONFIGURATION,bad.reason());
        }
    }
}
