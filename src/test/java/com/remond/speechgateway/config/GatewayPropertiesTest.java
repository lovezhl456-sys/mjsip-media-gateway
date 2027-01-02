package com.remond.speechgateway.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class GatewayPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void acceptsTheDefaultRtpPortPool() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties.Media media = context.getBean(GatewayProperties.class).media();
            assertThat(media.minPort()).isEqualTo(40_000);
            assertThat(media.maxPort()).isEqualTo(40_199);
            assertThat(media.isRtpPortPoolValid()).isTrue();
            assertThat(media.idleKeepalive()).isFalse();
        });
    }

    @Test
    void bindsIdleKeepaliveWhenExplicitlyEnabled() {
        withPortRange(40_000, 40_199).withPropertyValues("gateway.media.idle-keepalive=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(GatewayProperties.class).media().idleKeepalive()).isTrue();
        });
    }

    @Test
    void acceptsTwoNormalizedCandidatesAndAnOddUpperBoundAtTheUdpLimit() {
        // 40001..40004 归一化为 RTP 40002..40004。
        withPortRange(40_001, 40_004).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(GatewayProperties.class).media().isRtpPortPoolValid()).isTrue();
        });

        // 65531..65535 归一化为 RTP 65532..65534，其中最大 RTCP 为 65535。
        withPortRange(65_531, 65_535).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(GatewayProperties.class).media().isRtpPortPoolValid()).isTrue();
        });
    }

    @Test
    void rejectsPortsOutsideTheUdpRangeDuringConfigurationBinding() {
        assertInvalidRange(0, 40_002, "RTP min-port 必须在 1..65535");
        assertInvalidRange(40_000, 65_536, "RTP max-port 必须在 1..65535");
    }

    @Test
    void rejectsReversedAndStepZeroRangesAfterMediaCoreNormalization() {
        assertInvalidRange(40_004, 40_000, "RTP 端口池");
        assertInvalidRange(40_000, 40_001, "RTP 端口池");
        assertInvalidRange(40_001, 40_002, "RTP 端口池");
    }

    @Test
    void rejectsUnsupportedAgentSettingsDuringConfigurationBinding() {
        withAgent(48_000, 2_000).run(context -> assertBindingFailure(context, "Agent sample-rate"));
        withAgent(16_000, 19).run(context -> assertBindingFailure(context, "max-buffered-milliseconds"));
        withAgent(16_000, 60_001).run(context -> assertBindingFailure(context, "max-buffered-milliseconds"));
    }

    @Test
    void rejectsUnsafeMediaTimingDuringConfigurationBinding() {
        withMediaTiming(140, 30).run(context -> assertThat(context).hasNotFailed());
        for (int ms : new int[]{141,180,200,220,2000}) {
            withMediaTiming(ms,30).run(context -> assertBindingFailure(context, "jitter-buffer-ms"));
        }
        withMediaTiming(-1, 30).run(context -> assertBindingFailure(context, "jitter-buffer-ms"));
        withMediaTiming(50, 0).run(context -> assertBindingFailure(context, "RTP timeout"));
    }

    private ApplicationContextRunner withPortRange(int minimum, int maximum) {
        return contextRunner.withPropertyValues(
                "gateway.media.bind-address=127.0.0.1",
                "gateway.media.advertise-address=127.0.0.1",
                "gateway.media.min-port=" + minimum,
                "gateway.media.max-port=" + maximum,
                "gateway.media.jitter-buffer-ms=50",
                "gateway.media.rtp-timeout-seconds=30");
    }

    private ApplicationContextRunner withAgent(int sampleRate, int maxBufferedMilliseconds) {
        return contextRunner.withPropertyValues(
                "gateway.agent.sample-rate=" + sampleRate,
                "gateway.agent.max-buffered-milliseconds=" + maxBufferedMilliseconds);
    }

    private ApplicationContextRunner withMediaTiming(int jitterBufferMs, int rtpTimeoutSeconds) {
        return contextRunner.withPropertyValues(
                "gateway.media.bind-address=127.0.0.1",
                "gateway.media.advertise-address=127.0.0.1",
                "gateway.media.min-port=40000",
                "gateway.media.max-port=40199",
                "gateway.media.jitter-buffer-ms=" + jitterBufferMs,
                "gateway.media.rtp-timeout-seconds=" + rtpTimeoutSeconds);
    }

    private void assertInvalidRange(int minimum, int maximum, String expectedMessage) {
        withPortRange(minimum, maximum).run(context -> assertBindingFailure(context, expectedMessage));
    }

    private static void assertBindingFailure(
            org.springframework.boot.test.context.assertj.AssertableApplicationContext context,
            String expectedMessage) {
        assertThat(context).hasFailed();
        assertThat(context.getStartupFailure())
                .hasRootCauseInstanceOf(BindValidationException.class)
                .hasStackTraceContaining(expectedMessage);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayProperties.class)
    static class PropertiesConfiguration {
    }
}
