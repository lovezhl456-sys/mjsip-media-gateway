package com.remond.speechgateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.operations.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class OperationsControllerTest {
    private final CallDesk desk = mock(CallDesk.class);
    private final OperationsController api;
    private final String ticket;

    OperationsControllerTest() {
        var trace = mock(TraceHub.class);
        when(trace.enabled()).thenReturn(true);
        api = new OperationsController(desk, trace, mock(BufferPolicies.class), mock(PromptLibrary.class),
                new ObjectMapper(), 8080);
        var data = (Map<?, ?>) api.workspace(request("")).getBody();
        ticket = (String) data.get("ticket");
    }

    private MockHttpServletRequest request(String body) {
        var req = new MockHttpServletRequest("POST", "/v1/operations/command");
        req.setServerName("127.0.0.1");
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("X-Voice-Console", "1");
        req.addHeader("Origin", "http://127.0.0.1:8080");
        if (ticket != null) req.addHeader("X-Voice-Operation", ticket);
        req.setContentType("application/json");
        req.setContent(body.getBytes(StandardCharsets.UTF_8));
        return req;
    }

    @Test void missingObjectUnknownFieldAndMissingTicketDoNotExecute() {
        for (String invalid : java.util.List.of("null", "{", "{\"surprise\":true}"))
            assertThat(api.execute(request(invalid)).getStatusCode().value()).isEqualTo(400);
        var noTicket = request("{}");
        noTicket.removeHeader("X-Voice-Operation");
        assertThat(api.execute(noTicket).getStatusCode().value()).isEqualTo(403);
        verify(desk, never()).execute(any());
    }

    @Test void unexpectedFailureIsNotReportedAsMalformedJsonOrRetriedByController() {
        when(desk.execute(any())).thenThrow(new NullPointerException("hidden"))
                .thenReturn(new CallDesk.Result("a", "failed", "", "内部异常"))
                .thenReturn(new CallDesk.Result("b", "rejected", "", "状态变化"))
                .thenReturn(new CallDesk.Result("c", "queued", "item", ""));
        var response = api.execute(request("{}"));
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().toString()).doesNotContain("hidden");
        for (int status : new int[]{500, 409, 200})
            assertThat(api.execute(request("{}")).getStatusCode().value()).isEqualTo(status);
        verify(desk, times(4)).execute(any());
    }
}
