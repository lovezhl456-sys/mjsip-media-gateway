package com.remond.speechgateway.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("gateway.setup")
@Validated
public record SessionSetupProperties(
        @DefaultValue("4") @Min(1) @Max(64) int workers,
        @DefaultValue("128") @Min(1) @Max(4096) int queueCapacity,
        @DefaultValue("2000") @Min(1) @Max(60000) long localTimeoutMs,
        @DefaultValue("15000") @Min(1) @Max(60000) long sipTimeoutMs) {

    public SessionSetupProperties {
        if (localTimeoutMs > sipTimeoutMs) {
            throw new IllegalArgumentException("本地建呼超时不得超过 SIP 应答超时");
        }
    }
}
