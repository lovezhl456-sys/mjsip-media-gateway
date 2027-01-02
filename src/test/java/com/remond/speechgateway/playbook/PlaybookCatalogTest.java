package com.remond.speechgateway.playbook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.store.PlaybookCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlaybookCatalogTest {
    @TempDir Path home;
    private PlaybookCatalog open() throws IOException {
        return new PlaybookCatalog(home, Set.of("9988", "9990"), new ObjectMapper(), "9988", "");
    }

    @Test void versionPinnedCallsSurviveReleaseRestoreDisableAndRestart() throws Exception {
        Playbook first;
        String original;
        try (var store = open()) {
            first = store.select("9988");
            assertEquals(1, first.version());
            original = store.state().releases().get("service@1").source();
            var next = original.replace("售后与预约演练", "接听二组");
            store.saveDraft(1, next);
            assertEquals(first.name(), store.select("9988").name());
            assertThrows(PlaybookCatalog.Conflict.class, () -> store.saveDraft(1, original));
            assertThrows(IllegalArgumentException.class, () -> store.publish(2, "9989", "service"));
            store.publish(2, "9988", "service");
            assertEquals("接听二组", store.select("9988").name());
            assertEquals(2, store.select("9988").version());
            var second = store.select("9988");
            assertEquals(1, first.version());
            assertEquals("售后与预约演练", first.name());
            store.restore(3, "9988", "service", 1);
            store.restore(4, "9990", "service", 2);
            assertEquals(2, second.version());
            assertEquals(1, store.select("9988").version());
            assertThrows(IllegalArgumentException.class, () -> store.restore(5, "9988", "service", 9));
            store.disable(5, "9988");
            assertNull(store.select("9988"));
        }
        try (var reopened = open()) {
            assertNull(reopened.select("9988"));
            assertEquals(2, reopened.select("9990").version());
            assertEquals(original, reopened.state().releases().get("service@1").source());
            assertEquals(6, reopened.state().revision());
            assertEquals("接听二组", reopened.state().drafts().get("service").name());
            assertEquals(5, reopened.state().changes().size());
        }
    }

    @Test void failedWritesNeverSwapTheLiveSnapshotAndCorruptStateDoesNotReinitialize() throws Exception {
        try (var catalog = open()) {
            Path disk = home.resolve("catalog.json");
            Files.move(disk, home.resolve("preserved"));
            Files.createDirectory(disk);
            assertThrows(IOException.class, () -> catalog.publish(1, "9988", "order_lookup"));
            assertEquals("service", catalog.select("9988").id());
            assertEquals(1, catalog.state().revision());
        }
        assertThrows(IOException.class, this::open);
    }

    @Test void invalidStorageIsIsolatedAndNeverFallsThroughToTheOrdinaryModel() throws Exception {
        var file = home.resolve("catalog.json");
        Files.writeString(file, "invalid");
        var env = new org.springframework.mock.env.MockEnvironment().withProperty("gateway.playbooks.directory", home.toString());
        var mode = com.remond.speechgateway.provider.openai.SpeechSettings.Mode.ATD_CASCADE;
        var routes = new com.remond.speechgateway.routing.SipRoutingProperties(java.util.Map.of(
                "9988", new com.remond.speechgateway.routing.SipRoutingProperties.Route(mode,null,8000,false,10,false,true),
                "9989", new com.remond.speechgateway.routing.SipRoutingProperties.Route(mode,null,8000,false,10)), null);
        try (var app = new com.remond.speechgateway.playbook.runtime.PlaybookService(routes, new ObjectMapper(), env, null)) {
            assertFalse(app.enabled());
            assertTrue(app.manages("9988"));
            assertFalse(app.manages("9989"));
            assertThrows(IllegalStateException.class, () -> app.open("9988","call"));
            assertEquals("invalid", Files.readString(file));
        }
    }

    @Test void onlyOneWriterAndNoImplicitRoute() throws Exception {
        try (var store = new PlaybookCatalog(home, Set.of("9988"), new ObjectMapper(), "", "")) {
            assertTrue(store.state().releases().isEmpty());
            assertNull(store.select("9988"));
            assertThrows(java.nio.channels.OverlappingFileLockException.class, this::open);
            assertThrows(IllegalArgumentException.class, () -> store.saveDraft(1, "id: broken"));
            assertEquals(1, store.state().revision());
        }
    }
}
