package com.remond.speechgateway.playbook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.playbook.store.RunStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlaybookRunStoreTest {
    @TempDir Path home;
    private final String id = UUID.randomUUID().toString();
    private RunStore reopen() throws Exception { return new RunStore(home, new ObjectMapper()); }
    private RunStore.Report report() {
        var start = new FlowPort.Event(1, "menu", "delivered", "menu", 5, "", 10);
        var cut = new FlowPort.Event(2, "confirm", "prompt_revoked", "confirm", 7, "interrupted", 54);
        var submit = new FlowPort.Event(3, "submit", "requested", "submit", 9, "SUBMIT", 104);
        var result = new FlowPort.Event(4, "submit", "transaction", "submit", 9, "accepted", 110);
        return new RunStore.Report(id, "9988", "service", 1, 0, 200, "submit", "hangup",
                List.of(start, cut, submit, result), 0);
    }

    @Test void retriesSurviveRestartUseOneIdAndOnlySummarizeCompletedPrompts() throws Exception {
        var store = reopen();
        store.append(report(), false);
        var keys = new ArrayList<String>();
        assertTrue(store.deliverNext(100, (key, data) -> {
            keys.add(key);
            assertFalse(data.toString().contains("confirm"));
            assertTrue(data.toString().contains("accepted"));
            assertEquals(1, ((List<?>)data.get("delivered")).size());
            return false;
        }));
        var again = reopen();
        assertFalse(again.deliverNext(101, (key, data) -> true));
        assertTrue(again.deliverNext(2200, (key, data) -> { keys.add(key); return true; }));
        assertEquals(List.of(id, id), keys);
        var fresh = reopen();
        fresh.append(report(), false);
        assertFalse(fresh.deliverNext(9000, (key, data) -> true));
        assertEquals("received", fresh.detail(id).run().state());
        assertEquals(2, fresh.detail(id).run().attempts());
        assertThrows(IllegalArgumentException.class, () -> fresh.retry(id));
    }

    @Test void exhaustionNeedsManualReplayWithTheSameKey() throws Exception {
        var store = reopen();
        store.append(report(), false);
        for (int i = 0; i < 6; i++) assertTrue(store.deliverNext(i * 100000L, (key, data) -> false));
        assertEquals("failed", store.detail(id).run().state());
        assertFalse(store.deliverNext(1000000, (key, data) -> true));
        store.retry(id);
        assertTrue(reopen().deliverNext(1, (key, data) -> key.equals(id)));
        assertEquals("received", reopen().detail(id).run().state());
    }

    @Test void reservationAndFinalReceiptAreDurableEvenAcrossHangup() throws Exception {
        var store = reopen();
        String request = id + "-9";
        assertNull(store.reserve(request));
        store.append(report(), true);
        assertEquals("submitted", reopen().reserve(request).outcome());
        store.record(request, "accepted", "receipt");
        assertEquals("accepted", reopen().reserve(request).outcome());
        assertEquals("accepted", reopen().detail(id).receipts().getFirst().outcome());
        assertFalse(store.deliverNext(9999, (key, data) -> true));
    }
}
