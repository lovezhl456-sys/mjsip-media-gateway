package com.remond.speechgateway.web;

import com.remond.speechgateway.media.MediaCoreRuntime;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.SipUdpServer;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** Readiness for new calls. Port saturation is reported separately from infrastructure failure. */
@Component("speechGatewayHealth")
public final class GatewayHealthIndicator implements HealthIndicator {

    private final MediaCoreRuntime mediaCore;
    private final SipUdpServer sipUdp;
    private final SessionManager sessions;

    public GatewayHealthIndicator(MediaCoreRuntime mediaCore, SipUdpServer sipUdp, SessionManager sessions) {
        this.mediaCore = mediaCore;
        this.sipUdp = sipUdp;
        this.sessions = sessions;
    }

    @Override
    public Health health() {
        int mediaShards = mediaCore.readyShardCount();
        boolean sipRunning = sipUdp.isRunning();
        boolean udpReady = mediaCore.isUdpReady();
        boolean mediaReady = mediaShards > 0 && udpReady;
        boolean ready = mediaReady && sipRunning && sessions.isRunning();
        int availableSlots = sessions.availableMediaSlots();
        Health.Builder builder = ready ? Health.up() : Health.down();
        return builder
                .withDetail("mediaCore", mediaReady ? "UP" : "DOWN")
                .withDetail("udpTransport", udpReady ? "UP" : "DOWN")
                .withDetail("sipUdp", sipRunning ? "UP" : "DOWN")
                .withDetail("readyMediaShards", mediaShards)
                .withDetail("availableMediaSlots", availableSlots)
                .withDetail("acceptingNewCalls", ready && sessions.hasAdmissionCapacity())
                .build();
    }
}
