package com.remond.speechgateway.provider.atd.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConnectionHintsTest {
    private int attempts;
    private boolean available = true;
    private final ConnectionHints hints = new ConnectionHints(() -> {
        attempts++;
        return available;
    }, true, true, true, true);

    @Test void partialNeedsEnoughChineseAndElapsedAudioAndStopsOnRequest() {
        hints.begin(1000, false);
        hints.partial(1799, "现在说话");
        hints.partial(1800, "OK现在");
        assertEquals(0, attempts);
        hints.partial(1800, "现在说话");
        hints.partial(4299, "还是现在");
        assertEquals(1, attempts);
        hints.partial(4300, "还是现在");
        hints.requested();
        hints.resumed(8000);
        hints.eager(8200);
        hints.partial(8200, "请等一下");
        hints.progress(8200, 8200);
        assertEquals(2, attempts);
        hints.begin(8200, false);
        hints.eager(8500);
        assertEquals(3, attempts);
    }

    @Test void resumptionRetainsRecentOverlapButRecheckingDoesNotExtendExpiry() {
        hints.begin(0, true);
        hints.partial(800, "请等一下");
        hints.resumed(1200);
        hints.progress(1420, 1420);
        hints.progress(1440, 1340);
        assertEquals(1, attempts);
        hints.progress(1460, 1380);
        assertEquals(2, attempts);
        hints.progress(3280, 3280);
        hints.progress(3300, 3240);
        assertEquals(2, attempts);
        hints.progress(3320, 3280);
        hints.eager(7000);
        hints.progress(7300, 7300);
        assertEquals(3, attempts);
    }

    @Test void busyChannelRetriesAfterResumeButClearsPendingRetriesOnRequest() {
        available = false;
        hints.begin(0, true);
        hints.partial(800, "请等一下");
        hints.resumed(820);
        hints.progress(840, 840);
        assertEquals(2, attempts);
        available = true;
        hints.progress(860, 860);
        hints.progress(880, 880);
        assertEquals(3, attempts);
        hints.begin(1000, true);
        available = false;
        hints.partial(1800, "请等一下");
        hints.requested();
        hints.progress(1820, 1820);
        assertEquals(4, attempts);
    }

    @Test void disablingRefreshAlsoDisablesRetainAndRecheck() {
        ConnectionHints noRefresh = new ConnectionHints(() -> { attempts++; return true; },
                true, false, true, true);
        noRefresh.begin(0, true);
        noRefresh.partial(800, "有个问题");
        noRefresh.progress(1440, 1440);
        noRefresh.progress(3800, 3800);
        assertEquals(1, attempts);
        noRefresh.resumed(4000);
        noRefresh.partial(4020, "有个问题");
        assertEquals(2, attempts);
    }
}
