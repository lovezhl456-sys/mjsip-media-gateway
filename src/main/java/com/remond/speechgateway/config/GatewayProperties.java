package com.remond.speechgateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties(prefix = "gateway")
@Validated
public record GatewayProperties(@Valid Sip sip, @Valid Media media, @Valid Agent agent) {

    public GatewayProperties {
        sip = sip == null ? new Sip("127.0.0.1", 5070, "127.0.0.1") : sip;
        media = media == null ? new Media("127.0.0.1", "127.0.0.1", 40000, 40199, 50, 30) : media;
        agent = agent == null ? new Agent(16000, 2000) : agent;
    }

    public record Sip(
            @NotBlank(message = "SIP bind-address 不能为空") String bindAddress,
            @Min(value = 0, message = "SIP port 必须在 0..65535")
            @Max(value = 65_535, message = "SIP port 必须在 0..65535") int port,
            @NotBlank(message = "SIP advertise-address 不能为空") String advertiseAddress,
            @Min(0) @Max(5000) int answerDelayMs,
            @DefaultValue("4") @Min(1) @Max(8) int signalingShards) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Sip {}

        public Sip(String bindAddress, int port, String advertiseAddress) {
            this(bindAddress, port, advertiseAddress, 0);
        }

        public Sip(String bindAddress, int port, String advertiseAddress, int answerDelayMs) {
            this(bindAddress, port, advertiseAddress, answerDelayMs, 4);
        }
    }

    public record Media(
            @NotBlank(message = "RTP bind-address 不能为空") String bindAddress,
            @NotBlank(message = "RTP advertise-address 不能为空") String advertiseAddress,
            @Min(value = 1, message = "RTP min-port 必须在 1..65535")
            @Max(value = 65_535, message = "RTP min-port 必须在 1..65535")
            int minPort,
            @Min(value = 1, message = "RTP max-port 必须在 1..65535")
            @Max(value = 65_535, message = "RTP max-port 必须在 1..65535")
            int maxPort,
            @Min(value = 0, message = "RTP jitter-buffer-ms 必须在 0..140")
            @Max(value = BufferPolicy.LIMIT, message = "RTP jitter-buffer-ms 必须在 0..140")
            int jitterBufferMs,
            @Min(value = 1, message = "RTP timeout 必须在 1..3600 秒")
            @Max(value = 3_600, message = "RTP timeout 必须在 1..3600 秒")
            int rtpTimeoutSeconds,
            boolean idleKeepalive,
            @org.springframework.boot.context.properties.bind.DefaultValue("1") int schedulerShards) {

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Media {}

        public Media(String bindAddress, String advertiseAddress, int minPort, int maxPort, int jitterBufferMs,
                int rtpTimeoutSeconds) {
            this(bindAddress, advertiseAddress, minPort, maxPort, jitterBufferMs, rtpTimeoutSeconds, false, 1);
        }

        public Media(String bindAddress, String advertiseAddress, int minPort, int maxPort, int jitterBufferMs,
                int rtpTimeoutSeconds, boolean idleKeepalive) {
            this(bindAddress, advertiseAddress, minPort, maxPort, jitterBufferMs, rtpTimeoutSeconds, idleKeepalive, 1);
        }

        @AssertTrue(message = "媒体调度分片必须为 1、2 或 4，且不得超过 critical worker 预算")
        public boolean isSchedulerShardCountValid() {
            return (schedulerShards == 1 || schedulerShards == 2 || schedulerShards == 4)
                    && schedulerShards <= Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        }

        /**
         * Media Core 会将 RTP 下界向上取偶数、上界向下取偶数，并为 RTCP 保留 RTP+1。
         * 差值小于 2 时不足两个偶数 RTP 候选，无法并发建立两路会话。
         */
        @AssertTrue(message = "RTP 端口池经 Media Core 偶数归一化后至少需要两个候选，且最大 RTP+1 不得超过 65535")
        public boolean isRtpPortPoolValid() {
            if (minPort < 1 || minPort > 65_535 || maxPort < 1 || maxPort > 65_535) {
                return false;
            }
            int normalizedMin = (minPort & 1) == 0 ? minPort : minPort + 1;
            int normalizedMax = (maxPort & 1) == 0 ? maxPort : maxPort - 1;
            return normalizedMax - normalizedMin >= 2 && normalizedMax + 1 <= 65_535;
        }
    }

    public record Agent(
            int sampleRate,
            @Min(value = 20, message = "Agent max-buffered-milliseconds 必须在 20..60000")
            @Max(value = 60_000, message = "Agent max-buffered-milliseconds 必须在 20..60000")
            int maxBufferedMilliseconds) {

        @AssertTrue(message = "Agent sample-rate 只支持 8000 或 16000")
        public boolean isSampleRateSupported() {
            return sampleRate == 8_000 || sampleRate == 16_000;
        }
    }
}
