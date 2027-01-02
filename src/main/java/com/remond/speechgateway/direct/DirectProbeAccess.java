package com.remond.speechgateway.direct;

import com.remond.speechgateway.routing.DirectPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 只开放直连拨测所需的本通只读结果，禁止工作台跨域操作通话管理接口。 */
@RestController
@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")
public final class DirectProbeAccess implements WebMvcConfigurer {
    private final DirectPolicy policy;
    private final SessionManager sessions;

    private final PeerProbes peers;

    public DirectProbeAccess(DirectPolicy policy, SessionManager sessions, Environment env, ObjectMapper json) {
        this.peers = new PeerProbes(env, json, policy);
        this.policy = policy;
        this.sessions = sessions;
    }

    @Override public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/direct/ice").allowedOrigins(policy.origins().toArray(String[]::new))
                .allowedHeaders("X-Voice-ICE").allowedMethods("POST");
        registry.addMapping("/direct/help/*").allowedOrigins(policy.origins().toArray(String[]::new))
                .allowedHeaders("Authorization").allowedMethods("POST");
        for (var path : List.of("/direct/status", "/direct/probes/*/translation", "/direct/probes/*/live-probe",
                "/direct/probes/*/dialogue-probe", "/direct/probes/*/speech-probe", "/direct/probes/*/order-probe")) {
            registry.addMapping(path).allowedOrigins(policy.origins().toArray(String[]::new)).allowedMethods("GET");
        }
    }

    /** 请求当前浏览器 ICE 配置。要求已允许的本机来源和 X-Voice-ICE 标记，条件不符返回 403。 */
    @PostMapping("/direct/ice")
    public ResponseEntity<?> ice(HttpServletRequest req) {
        String origin=req.getHeader("Origin");
        if(!"127.0.0.1".equals(req.getRemoteAddr()) || origin==null || !policy.origins().contains(origin)
                || !"1".equals(req.getHeader("X-Voice-ICE"))) return ResponseEntity.status(403).build();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(policy.ice().configuration());
    }

    /** 读取当前直连 WebRTC 探针的 translation 或 live-probe 信息。会话已变或标识无效返回 404。 */
    @GetMapping("/direct/probes/{id}/{kind}")
    public ResponseEntity<?> probe(@PathVariable String id, @PathVariable String kind) {
        if (!id.matches("probe-[a-f0-9]{32}")) return ResponseEntity.notFound().build();
        GatewaySession session = sessions.find(id).orElse(null);
        if (session == null) return ResponseEntity.notFound().build();
        var snapshot = session.snapshot();
        if (!snapshot.remoteRtpAddress().startsWith("webrtc:")) return ResponseEntity.notFound().build();
        if (peers.handles(snapshot.calledNumber())) {
            ResponseEntity<?> result = peers.fetch(snapshot.calledNumber(), id, kind);
            // 等待下游时可能已挂断，同一个探针名也不能向后续会话返回上一通数据。
            return sessions.find(id).orElse(null) == session ? result : ResponseEntity.notFound().build();
        }
        return switch (kind) {
            case "translation" -> ResponseEntity.ok(session.translationCaptions());
            case "live-probe" -> ResponseEntity.ok(session.liveProbeEvents());
            default -> ResponseEntity.notFound().build();
        };
    }
}
