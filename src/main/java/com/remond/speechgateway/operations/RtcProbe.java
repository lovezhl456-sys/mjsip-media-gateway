package com.remond.speechgateway.operations;

import com.remond.speechgateway.media.webrtc.IcePolicy;
import com.remond.speechgateway.media.webrtc.ProbeIdentity;
import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.service.SessionManager;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="gateway.voice-test.enabled",havingValue="true")
public final class RtcProbe {
    public record Request(String action,String id,String sdp) {}
    private final SessionManager sessions;
    private final IcePolicy ice;
    private final ScheduledThreadPoolExecutor deadline=new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("media-check-timeout").daemon().factory());
    private final boolean local;
    private Trial active;
    private ScheduledFuture<?> expiration;

    private record Trial(String id,SessionManager.AudioProbe leg,ProbeIdentity identity) implements AutoCloseable {
        @Override public void close() throws IOException {
            try {leg.close();} finally {identity.close();}
        }
    }

    public RtcProbe(SessionManager sessions,Environment env,com.remond.speechgateway.config.GatewayProperties properties) {
        this.sessions=sessions;
        ice=new IcePolicy(env);
        local="127.0.0.1".equals(properties.media().bindAddress()) &&
                "127.0.0.1".equals(properties.media().advertiseAddress());
        deadline.setRemoveOnCancelPolicy(true);
    }

    public Map<String,Object> capabilities() {return local?ice.capabilities():Map.of();}

    public synchronized Map<String,Object> perform(Request request) throws IOException {
        if(!local || deadline.isShutdown()) throw new IllegalStateException("自检不可用");
        if(request==null || request.action()==null) throw new IllegalArgumentException();
        return switch(request.action()) {
            case "configuration" -> ice.configuration();
            case "open" -> open(request.sdp());
            case "finish" -> finish(request.id());
            default -> throw new IllegalArgumentException();
        };
    }

    private Map<String,Object> open(String sdp) throws IOException {
        if(active!=null) throw new IllegalStateException("自检进行中");
        if(sdp==null || sdp.length()>7400) throw new IllegalArgumentException();
        // 先拦截格式错误的提议，再准备短期身份。用户不能提交文件名或拨号目标。
        var format=WebRtcOffer.parse(sdp,"","").withCandidate(ice.candidate());
        String id=UUID.randomUUID().toString();
        var identity=ProbeIdentity.create();
        try {
            var offer=new WebRtcOffer(format.mid(),format.fingerprint(),format.format(),format.eventPt(),
                    format.eventRate(),identity.certificate(),identity.key(),format.candidate());
            var leg=sessions.openAudioProbe(offer);
            active=new Trial(id,leg,identity);
            expiration=deadline.schedule(() -> expire(id),20,TimeUnit.SECONDS);
            return Map.of("id",id,"answer",leg.answer(),"codec",offer.codec(),"maxSeconds",20);
        } catch(RuntimeException | Error failure) {
            if(active==null) identity.close();
            else finish(id);
            throw failure;
        }
    }

    private Map<String,Object> finish(String id) throws IOException {
        if(active==null || !active.id().equals(id)) throw new IllegalStateException("自检已结束");
        var trial=active;
        active=null;
        if(expiration!=null) expiration.cancel(false);
        expiration=null;
        try(trial) {return trial.leg().metrics();}
    }

    private synchronized void expire(String id) {
        if(active!=null && active.id().equals(id)) {
            try {finish(id);}
            catch(IOException failure) {throw new IllegalStateException("临时证书清理失败",failure);}
        }
    }

    @PreDestroy public synchronized void close() throws IOException {
        deadline.shutdownNow();
        if(active!=null) finish(active.id());
    }
}
