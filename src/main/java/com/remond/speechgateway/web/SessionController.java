package com.remond.speechgateway.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SessionSnapshot;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.provider.SpeechBackend.LiveProbeEvent;
import com.remond.speechgateway.provider.SpeechBackend.TranslationCaption;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SdpMediaOfferBuilder;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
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

    /** 查询会话列表，可按 call_id 精确筛选。没有匹配时返回空数组。 */
    @GetMapping
    public List<SessionSnapshot> list(@RequestParam(name = "call_id", required = false) String callId) {
        return sessions.list(callId);
    }

    /** 手工创建 RTP 会话，返回 201 和 Location。同键同参复用，协商冲突返回 409 与 session_parameters_conflict，参数无效返回 400，暂不可用返回 503。 */
    @PostMapping
    public ResponseEntity<SessionSnapshot> create(@RequestBody CreateSessionRequest request) {
        Codec codec = Codec.parse(request.codec() == null ? "PCMU" : request.codec());
        if (codec.extension() && !com.remond.speechgateway.media.dsp.NativeMedia.extended())
            throw new IllegalArgumentException("未启用扩展编码器");
        int modelRate = request.modelSampleRate() == null
                ? properties.agent().sampleRate()
                : request.modelSampleRate();
        SdpMediaOfferBuilder.RemoteRtp remote = SdpMediaOfferBuilder.parseRemoteRtp(request.remoteRtpAddress());
        GatewaySession session = sessions.create(SessionCreateCommand.manual(request.id(), request.callId(),
                remote, codec, modelRate, request.telephoneEventPayloadType()));
        return ResponseEntity.created(URI.create("/v1/sessions/" + session.id())).body(session.snapshot());
    }

    /** 读取指定会话当前代次、媒体地址和语音状态，找不到时返回 404。 */
    @GetMapping("/{id}")
    public SessionSnapshot get(@PathVariable String id) {
        return sessions.require(id).snapshot();
    }

    /** 读取翻译探针字幕。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。 */
    @GetMapping("/{id}/translation")
    public ResponseEntity<List<TranslationCaption>> translation(@PathVariable String id) {
        if (!id.matches("probe-[a-f0-9]{32}")) {
            return ResponseEntity.notFound().build();
        }
        return sessions.find(id).map(session -> ResponseEntity.ok(session.translationCaptions()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 读取 Live 探针事件。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。 */
    @GetMapping("/{id}/live-probe")
    public ResponseEntity<List<LiveProbeEvent>> liveProbe(@PathVariable String id) {
        if (!id.matches("probe-[a-f0-9]{32}")) {
            return ResponseEntity.notFound().build();
        }
        return sessions.find(id).map(session -> ResponseEntity.ok(session.liveProbeEvents()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** 关闭会话并等待清理。成功返回 204，不存在返回 404，清理超时返回 503 且后台继续释放。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        return sessions.close(id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    /** 外部打断并清空旧音频。省略代次时自动加一，显式跳代返回 400，不支持外部打断返回 409。成功返回 generation_changed 事件。 */
    @PostMapping("/{id}/interrupt")
    public GenerationChangedEvent interrupt(
            @PathVariable String id,
            @RequestBody(required = false) InterruptRequest request) {
        long requested = request == null || request.generation() == null ? 0 : request.generation();
        if (request != null && request.generation() != null && requested <= 0)
            throw new IllegalArgumentException("generation 必须为正整数");
        String reason = request == null ? null : request.reason();
        long generation = sessions.require(id).interrupt(requested, reason);
        return new GenerationChangedEvent(id, generation,
                reason == null || reason.isBlank() ? "interrupt" : reason);
    }

    public record CreateSessionRequest(
            String id,
            @JsonProperty("call_id") String callId,
            @JsonProperty(value="remote_rtp_address", required=true) String remoteRtpAddress,
            String codec,
            @JsonProperty("model_sample_rate") Integer modelSampleRate,
            @JsonProperty("telephone_event_payload_type") Integer telephoneEventPayloadType) {
    }

    public record InterruptRequest(Long generation, String reason) {
    }
}
