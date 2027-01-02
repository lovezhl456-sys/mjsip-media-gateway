package com.remond.speechgateway.operations;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.remond.speechgateway.service.SessionManager;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ControlActionTest {
    private final CallDesk.Target target = new CallDesk.Target("call", "A", 0, 1);
    private final String key = UUID.randomUUID().toString();

    private CallDesk.Command command(String action, String scope) {
        return new CallDesk.Command(key, action, target, System.currentTimeMillis() + 10000,
                null, null, null, null, null, null, null, null, scope);
    }

    @ParameterizedTest
    @ValueSource(strings={"play","stop","pausePlayback","resumePlayback","setMute","cancelTransfer",
            "bridge","unbridge","hangup","unknown"})
    void rejectsMissingFieldsWithoutAnIncidentalNullPointer(String action) {
        assertThatThrownBy(() -> command(action,null).decode()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void unexpectedFailureIsRememberedAndCannotRepeatAnUncertainAction() throws Exception {
        var trace = mock(TraceHub.class);
        when(trace.active()).thenThrow(new NullPointerException("private"));
        var desk = new CallDesk(mock(SessionManager.class), Optional.empty(), trace, new PromptLibrary(""));
        try {
            var cmd = command("hangup", "leg");
            var result = desk.execute(cmd);
            assertThat(result.state()).isEqualTo("failed");
            assertThat(result.error()).doesNotContain("private");
            assertThat(desk.execute(cmd)).isSameAs(result);
            assertThatThrownBy(() -> desk.execute(command("hold", null))).isInstanceOf(IllegalStateException.class);
            verify(trace, times(1)).active();
        } finally { desk.close(); }
    }
}
