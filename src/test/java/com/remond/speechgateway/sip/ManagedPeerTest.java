package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedPeerTest {
    @Test void onlyExplicitManagedReadbackMayRetry(@TempDir Path dir) {
        var file=dir.resolve("id");
        assertThrows(IllegalArgumentException.class, () -> new ManagedPeer(file,5072,Set.of("9921")));
        for (String n : Set.of("9924","9934","9920","9941","9926","9901"))
            assertThrows(IllegalArgumentException.class, () -> new ManagedPeer(file,15972,Set.of(n)));
        var peer=new ManagedPeer(file,15972,Set.of("9921","9927"));
        assertFalse(peer.available("9927"));
        assertTrue(peer.available("9901"));
    }

    @Test void failedSpeechProcessWithdrawsOnlyReadback(@TempDir Path dir) throws Exception {
        var marker = dir.resolve("direct-voice.epoch");
        var ready = dir.resolve("direct-voice.ready");
        Files.writeString(marker,"1");
        var peer = new ManagedPeer(marker,15972,Set.of("9921","9927"));
        assertTrue(peer.available("9921"));
        assertFalse(peer.available("9927"));
        Files.createFile(ready);
        assertTrue(peer.available("9927"));
        Files.delete(ready);
        assertFalse(peer.available("9927"));
        assertTrue(peer.available("9901"));
        assertEquals(1,peer.revision());
    }

    @Test void ignoresIncompleteOrInvalidRevisions(@TempDir Path dir) throws Exception {
        var file=dir.resolve("id");
        var peer=new ManagedPeer(file,15972,Set.of("9921"));
        for (String token : new String[]{"","-1","abc","0","11111111111111111111"}) {
            Files.writeString(file,token);
            assertEquals(0,peer.read());
        }
        Files.writeString(file,"15");
        assertEquals(15,peer.read());
    }
}
