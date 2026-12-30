package com.remond.speechgateway.direct;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StandbyActivationTest {
    @TempDir Path root;
    private static final String ID = "b".repeat(32);
    private static final long DEAD = 2147483600L;

    private void activate(long old,String command) throws IOException {
        StandbyActivation.await(root,ID,old,new ByteArrayInputStream(command.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    @Test void requiresBothPipeAndExitFile() throws Exception {
        assertThrows(IOException.class,()->activate(DEAD,"A"));
        Files.createFile(root.resolve("exited-"+DEAD));
        assertThrows(IOException.class,()->activate(DEAD,""));
        assertThrows(IOException.class,()->activate(DEAD,"B"));
        activate(DEAD,"A");
        assertFalse(Files.exists(root.resolve("warm-"+ID)));
    }

    @Test void livingOwnerOrSymbolicExitEvidenceBlocksActivation() throws Exception {
        long current=ProcessHandle.current().pid();
        Path exit=Files.createFile(root.resolve("exited-"+current));
        assertThrows(IOException.class,()->activate(current,"A"));
        Files.createSymbolicLink(root.resolve("exited-"+DEAD),exit);
        assertThrows(IOException.class,()->activate(DEAD,"A"));
    }

    @Test void duplicateIdentityCannotClobberOtherReadiness() throws Exception {
        Path ready=Files.writeString(root.resolve("warm-"+ID),"other");
        assertThrows(IOException.class,()->activate(DEAD,"A"));
        assertEquals("other",Files.readString(ready));
        assertThrows(IOException.class,()->StandbyActivation.await(root,"../x",DEAD,System.in));
    }
}
