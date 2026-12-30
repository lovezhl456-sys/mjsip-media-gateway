package com.remond.speechgateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.remond.speechgateway.media.MediaCoreRuntime;
import java.util.Map;
import org.restcomm.media.core.scheduler.ServiceScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
@TestPropertySource(properties = {
    "gateway.sip.port=0", "gateway.media.min-port=45200", "gateway.media.max-port=45203"
})
class SpeechGatewayApplicationTest {

    @Autowired
    private MediaCoreRuntime mediaCoreRuntime;

    @Autowired
    private TestRestTemplate http;

    @Test
    void createsTheCompleteSpringApplicationContext() {
        assertThat(mediaCoreRuntime.isRunning()).isTrue();
        assertThat(http.getForEntity("/direct/status", String.class).getStatusCode().value()).isEqualTo(404);
        assertThat(http.getForEntity("/v1/direct/calls/disabled", String.class).getStatusCode().value()).isEqualTo(404);
        var health = http.getForEntity("/healthz", String.class);
        assertThat(health.getStatusCode().value()).isEqualTo(200);
        assertThat(health.getBody()).contains("\"udpTransport\":\"UP\"");
        var actuator = http.getForEntity("/actuator/health", String.class);
        assertThat(actuator.getStatusCode().value()).isEqualTo(200);
        assertThat(actuator.getBody()).contains("\"status\":\"UP\"");
        var prometheus = http.getForEntity("/actuator/prometheus", String.class);
        assertThat(prometheus.getStatusCode().value()).isEqualTo(200);
        assertThat(prometheus.getBody()).contains("speech_gateway_media_udp_ready 1.0");
        assertThat(http.getForEntity("/actuator/health/readiness", String.class).getStatusCode().value())
                .isEqualTo(200);
        assertThat(http.getForEntity("/actuator/health/liveness", String.class).getStatusCode().value())
                .isEqualTo(200);
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void sharedUdpShutdownFailsReadinessAndSetupWhileTheProcessStaysLive() {
        assertThat(http.postForEntity("/v1/sessions", createRequest("first"), String.class)
                .getStatusCode().value()).isEqualTo(201);
        assertThat(http.postForEntity("/v1/sessions", createRequest("second"), String.class)
                .getStatusCode().value()).isEqualTo(201);
        var saturated = http.getForEntity("/healthz", String.class);
        assertThat(saturated.getStatusCode().value()).isEqualTo(200);
        assertThat(saturated.getBody()).contains("\"udpTransport\":\"UP\"", "\"acceptingNewCalls\":false");
        http.delete("/v1/sessions/first");
        http.delete("/v1/sessions/second");

        var service = (ServiceScheduler) ReflectionTestUtils.getField(mediaCoreRuntime, "serviceScheduler");
        service.stop();
        assertThat(mediaCoreRuntime.readyShardCount()).isPositive();
        assertThat(mediaCoreRuntime.isUdpReady()).isFalse();
        var health = http.getForEntity("/healthz", String.class);
        assertThat(health.getStatusCode().value()).isEqualTo(503);
        assertThat(health.getBody()).contains("\"udpTransport\":\"DOWN\"", "\"acceptingNewCalls\":false");
        assertThat(http.getForEntity("/actuator/health/readiness", String.class)
                .getStatusCode().value()).isEqualTo(503);
        assertThat(http.getForEntity("/actuator/health/liveness", String.class)
                .getStatusCode().value()).isEqualTo(200);
        var rejected = http.postForEntity("/v1/sessions", createRequest("udp-stopped"), String.class);
        assertThat(rejected.getStatusCode().value()).isEqualTo(503);
        assertThat(rejected.getBody()).contains("media_udp_unavailable");
    }

    private static Map<String, String> createRequest(String id) {
        return Map.of("id", id, "remote_rtp_address", "127.0.0.1:31000");
    }
}
