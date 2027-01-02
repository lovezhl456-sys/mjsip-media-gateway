package com.remond.speechgateway.service;

import com.remond.speechgateway.domain.SessionState;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static com.remond.speechgateway.service.OutputRoute.*;

class OutputRouteTest {
    @Test void onlyTheCurrentOwnerOfTheCurrentGenerationMaySend() {
        assertThat(select(SessionState.ACTIVE, false, false, false, false, false)).isEqualTo(ORIGINAL);
        assertThat(select(SessionState.ACTIVE, false, false, true, true, true)).isEqualTo(PROMPT);
        assertThat(select(SessionState.ACTIVE, false, false, true, true, false)).isEqualTo(BLOCKED);
        assertThat(select(SessionState.ACTIVE, false, false, true, false, false)).isEqualTo(BRIDGE);
        for (var owner : values()) for (var origin : values()) {
            assertThat(owner.accepts(origin, 3, 3)).isEqualTo(owner == origin && owner != BLOCKED);
            assertThat(owner.accepts(origin, 3, 2)).isFalse();
            assertThat(owner.accepts(origin, 3, 4)).isFalse();
        }
    }

    @Test void noHolderCanOverrideMuteHangupOrClose() {
        for (var state : SessionState.values()) {
            for (boolean hold : new boolean[]{true, false}) {
                assertThat(select(state, false, true, true, hold, true)).isEqualTo(BLOCKED);
                assertThat(select(state, true, false, true, hold, true)).isEqualTo(BLOCKED);
                if (state != SessionState.ACTIVE) {
                    assertThat(select(state, false, false, true, hold, true)).isEqualTo(BLOCKED);
                    assertThat(select(state, false, false, false, false, false)).isEqualTo(BLOCKED);
                }
            }
        }
    }
}
