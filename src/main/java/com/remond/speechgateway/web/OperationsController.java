package com.remond.speechgateway.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.operations.BufferPolicies;
import com.remond.speechgateway.operations.CallDesk;
import com.remond.speechgateway.operations.PromptLibrary;
import com.remond.speechgateway.operations.TraceHub;
import com.remond.speechgateway.operations.RtcProbe;
import com.remond.speechgateway.support.ConsoleAccess;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequestMapping("/v1/operations")
public final class OperationsController {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private RtcProbe rtc;
    private final String ticket=UUID.randomUUID().toString();
    private final Semaphore slots=new Semaphore(4);
    private final CallDesk desk;
    private final TraceHub trace;
    private final BufferPolicies policies;
    private final PromptLibrary prompts;
    private final ObjectMapper json;
    private final int port;

    OperationsController(CallDesk desk,TraceHub trace,BufferPolicies policies,PromptLibrary prompts,ObjectMapper mapper,
                         @Value("${gateway.voice-test.console-port:8080}") int port) {
        this.desk=desk; this.trace=trace; this.policies=policies; this.prompts=prompts; this.port=port;
        json = SessionJson.strict(mapper).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    private boolean local(HttpServletRequest req) { return trace.enabled() && ConsoleAccess.local(req,port); }
    private ResponseEntity<Object> reply(int code,Object value) {
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options","nosniff").body(value);
    }
    private ResponseEntity<Object> error(int code,String text) { return reply(code,Map.of("error",text)); }

    /** 读取可操作的通话腿、策略和临时操作票。仅限本机控制台，未开放时返回 404。 */
    @GetMapping("/workspace")
    public ResponseEntity<Object> workspace(HttpServletRequest req) {
        if (!local(req)) return error(404,"本机呼控未开放");
        return reply(200,Map.of("ticket",ticket,"seats",desk.available(),"lines",desk.lines(),
                "calls",trace.heads(),"health",trace.health(),"policies",policies.view(),
                "prompts",prompts.prompts(),"now",System.currentTimeMillis(),
                "media",Map.of("nativeReady",com.remond.speechgateway.media.dsp.NativeMedia.available(),
                        "extended",com.remond.speechgateway.media.dsp.NativeMedia.extended(),
                        "adaptive",Boolean.getBoolean("mjsip.media.adaptive"),
                        "g711PacketMs",java.util.List.of(10,20,30,40),"sipRefresh",true,
                        "rtc",rtc==null?Map.of():rtc.capabilities())));
    }
    /** 按脱敏根 ID 读取本次进程或归档的逐腿信令、桥接步骤和媒体事件。未找到返回 404。 */
    @GetMapping("/trace")
    public ResponseEntity<Object> trace(HttpServletRequest req,@RequestParam String id) {
        if (!local(req)) return error(404,"本机呼控未开放");
        var selected=trace.trace(id);
        return selected==null?error(404,"本次记录不在近期轨迹内"):reply(200,selected);
    }

    /** 仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。 */
    @PostMapping({"/command","/policy","/rtc"})
    public ResponseEntity<Object> execute(HttpServletRequest req) {
        if (!local(req) || req.getHeader("Origin")==null || !ticket.equals(req.getHeader("X-Voice-Operation")))
            return error(403,"请从本机语音中控重新打开通话控制");
        if (req.getContentType()==null || !req.getContentType().split(";",2)[0].equalsIgnoreCase("application/json"))
            return error(415,"仅接受 JSON");
        if (!slots.tryAcquire()) return error(429,"请求较多，请稍后重试");
        try {
            var body=req.getInputStream().readNBytes(8193);
            if (body.length>8192) return error(413,"请求过大");
            if (req.getRequestURI().endsWith("/rtc")) {
                if(rtc==null) return error(404,"网页媒体自检未启用");
                var request=json.readValue(body,RtcProbe.Request.class);
                if (request == null) return error(400,"缺少自检参数");
                try {return reply(200,rtc.perform(request));}
                catch(IOException failure) {return error(503,"无法准备或清理临时媒体证书，请检查 OpenSSL");}
                catch(IllegalStateException busy) {return error(409,"自检已结束或正在使用，稍后再试");}
                catch(IllegalArgumentException invalid) {return error(422,"当前浏览器的音频提议不兼容");}
            }
            if (req.getRequestURI().endsWith("/policy")) {
                var change=json.readValue(body,BufferPolicies.Change.class);
                if (change==null || change.choice()==null) return error(400,"缺少线路参数");
                policies.save(change);
                return reply(200,policies.view());
            }
            var command=json.readValue(body,CallDesk.Command.class);
            if (command==null) return error(400,"缺少控制参数");
            var result=desk.execute(command);
            return reply(switch (result.state()) {
                case "failed" -> 500;
                case "invalid" -> 422;
                case "rejected" -> 409;
                default -> 200;
            }, result);
        } catch (JsonProcessingException invalid) {
            return error(400,"控制参数无效");
        } catch (IllegalArgumentException invalid) {
            return error(422,"请核对目标、时限、方向或缓冲范围");
        } catch (IllegalStateException conflict) {
            return error(409,"状态已变化，请刷新后重试");
        } catch (IOException failure) {
            return error(503,"本机策略读写失败，原值未修改");
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(OperationsController.class).error(
                    "stage=operation failure={}", failure.getClass().getSimpleName());
            return error(500,"呼控内部异常，请先核对通话状态");
        } finally { slots.release(); }
    }
}
