package com.remond.speechgateway.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SessionSnapshot;
import com.remond.speechgateway.provider.SpeechBackend.LiveProbeEvent;
import com.remond.speechgateway.provider.SpeechBackend.TranslationCaption;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SdpMediaOfferBuilder;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/sessions")
public class SessionController {

    private final SessionManager sessions;
    private final GatewayProperties properties;

    public SessionController(SessionManager sessions, GatewayProperties properties) {
        this.sessions = sessions;
        this.properties = properties;
    }

    @GetMapping
    public List<SessionSnapshot> list(@RequestParam(name = "call_id", required = false) String callId) {
        return sessions.list(callId);
    }

    @PostMapping
    public ResponseEntity<SessionSnapshot> create(@RequestBody CreateSessionRequest request) {
        Codec codec = Codec.parse(request.codec() == null ? "PCMU" : request.codec());
        int modelRate = request.modelSampleRate() == null
                ? properties.agent().sampleRate()
                : request.modelSampleRate();
        SdpMediaOfferBuilder.RemoteRtp remote = SdpMediaOfferBuilder.parseRemoteRtp(request.remoteRtpAddress());
        String offer = SdpMediaOfferBuilder.build(remote, codec, request.telephoneEventPayloadType());
        GatewaySession session = sessions.create(new SessionCreateCommand(
                request.id(),
                request.callId(),
                remote.toString(),
                codec,
                modelRate,
                offer));
        return ResponseEntity.created(URI.create("/v1/sessions/" + session.id())).body(session.snapshot());
    }

    @GetMapping("/{id}")
    public SessionSnapshot get(@PathVariable String id) {
        return sessions.require(id).snapshot();
    }

    @GetMapping("/{id}/translation")
    public ResponseEntity<List<TranslationCaption>> translation(@PathVariable String id) {
        if (!id.matches("probe-[a-f0-9]{32}")) {
            return ResponseEntity.notFound().build();
        }
        return sessions.find(id).map(session -> ResponseEntity.ok(session.translationCaptions()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/live-probe")
    public ResponseEntity<List<LiveProbeEvent>> liveProbe(@PathVariable String id) {
        if (!id.matches("probe-[a-f0-9]{32}")) {
            return ResponseEntity.notFound().build();
        }
        return sessions.find(id).map(session -> ResponseEntity.ok(session.liveProbeEvents()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        return sessions.close(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @PostMapping("/{id}/interrupt")
    public Map<String, Object> interrupt(
            @PathVariable String id,
            @RequestBody(required = false) InterruptRequest request) {
        long requested = request == null || request.generation() == null ? 0 : request.generation();
        String reason = request == null ? null : request.reason();
        long generation = sessions.require(id).interrupt(requested, reason);
        return Map.of(
                "type", "generation_changed",
                "session_id", id,
                "generation", generation,
                "reason", reason == null || reason.isBlank() ? "interrupt" : reason);
    }

    public record CreateSessionRequest(
            String id,
            @JsonProperty("call_id") String callId,
            @JsonProperty("remote_rtp_address") String remoteRtpAddress,
            String codec,
            @JsonProperty("model_sample_rate") Integer modelSampleRate,
            @JsonProperty("telephone_event_payload_type") Integer telephoneEventPayloadType) {
    }

    public record InterruptRequest(Long generation, String reason) {
    }
}
