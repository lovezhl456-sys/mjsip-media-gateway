package com.remond.speechgateway.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final GatewayHealthIndicator gatewayHealth;

    public HealthController(GatewayHealthIndicator gatewayHealth) {
        this.gatewayHealth = gatewayHealth;
    }

    /** 读取网关和各组件就绪状态。UP 返回 200，未就绪返回 503。 */
    @GetMapping("/healthz")
    public ResponseEntity<Map<String, Object>> health() {
        Health health = gatewayHealth.health();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", health.getStatus().getCode());
        body.put("components", health.getDetails());
        HttpStatus status = Status.UP.equals(health.getStatus()) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(body);
    }
}
