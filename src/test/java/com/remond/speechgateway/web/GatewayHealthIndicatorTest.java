package com.remond.speechgateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.remond.speechgateway.media.MediaCoreRuntime;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.SipUdpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.HttpStatus;

class GatewayHealthIndicatorTest {

    @Test
    void reportsDependencyFailureSeparatelyFromPortSaturation() {
        MediaCoreRuntime mediaCore = mock(MediaCoreRuntime.class);
        SipUdpServer sipUdp = mock(SipUdpServer.class);
        SessionManager sessions = mock(SessionManager.class);
        when(mediaCore.readyShardCount()).thenReturn(1);
        when(mediaCore.isUdpReady()).thenReturn(true);
        when(sessions.isRunning()).thenReturn(true);
        when(sessions.availableMediaSlots()).thenReturn(0);
        when(sipUdp.isRunning()).thenReturn(true);
        GatewayHealthIndicator indicator = new GatewayHealthIndicator(mediaCore, sipUdp, sessions);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat(new HealthController(indicator).health().getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(indicator.health().getDetails()).containsEntry("acceptingNewCalls", false);
        when(sessions.availableMediaSlots()).thenReturn(1);
        assertThat(indicator.health().getDetails()).containsEntry("acceptingNewCalls", false);
        when(sessions.hasAdmissionCapacity()).thenReturn(true);
        assertThat(indicator.health().getDetails()).containsEntry("acceptingNewCalls", true);
        when(mediaCore.isUdpReady()).thenReturn(false);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.health().getDetails())
                .containsEntry("udpTransport", "DOWN")
                .containsEntry("readyMediaShards", 1)
                .containsEntry("acceptingNewCalls", false);

        when(mediaCore.isUdpReady()).thenReturn(true);
        when(mediaCore.readyShardCount()).thenReturn(0);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(new HealthController(indicator).health().getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
