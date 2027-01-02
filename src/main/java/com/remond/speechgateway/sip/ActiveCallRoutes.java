package com.remond.speechgateway.sip;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import com.remond.speechgateway.routing.DirectPolicy;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.sip.relay.RelayClient;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 原拨测站 Active Call 和独立 Java 业务进程。只允许固定同机对端和显式选择的 WebRTC 分机。 */
@Component
@ConditionalOnProperty(prefix = "gateway.direct", name = "enabled", havingValue = "true")
public final class ActiveCallRoutes implements com.remond.speechgateway.service.BrowserPeer {
    private static final Set<String> SUPPORTED = Set.of("9920", "9921", "9922", "9923", "9924", "9925",
            "9926", "9927", "9930", "9933", "9934", "9940", "9941");
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private CallTrace tracing = CallTrace.OFF;
    private final ManagedPeer managed;
    private final RelayClient relay;
    private final int port;
    private final boolean protectedSeat;
    private final boolean recoverBusiness;
    private final Set<String> javaRoutes;
    private final Set<String> routes;

    public ActiveCallRoutes(DirectPolicy policy, Environment env, java.util.Optional<ManagedPeer> owner) {
        managed = owner.orElse(null);
        protectedSeat = policy.protectedSeat();
        recoverBusiness = policy.recoverBusiness();
        port = env.getProperty("gateway.direct.active-call-port", Integer.class, 5072);
        routes = policy.activeRoutes();
        javaRoutes = policy.javaRoutes();
        String identity=env.getProperty("gateway.direct.relay-identity","");
        if (!identity.isEmpty() && (!protectedSeat || !javaRoutes.equals(Set.of("9989"))))
            throw new IllegalArgumentException("Relay requires a protected 9989 pair");
        relay=identity.isEmpty()?null:new RelayClient(java.nio.file.Path.of(identity));
        if (port < 1024 || port > 65535 || !SUPPORTED.containsAll(routes)
                || java.util.stream.Stream.concat(routes.stream(),javaRoutes.stream()).anyMatch(id -> policy.route(id) == null
                || !policy.route(id).acceptsAgent())) {
            throw new IllegalArgumentException("Expected explicitly enabled local AI extensions");
        }
    }

    public Function<SpeechBackend.Output, SpeechBackend> endpoint(String id, SessionCreateCommand request) {
        boolean business = request.calledNumber() != null && javaRoutes.contains(request.calledNumber());
        if (request.webRtc() == null || request.calledNumber() == null || (!business && !routes.contains(request.calledNumber()))) {
            return null;
        }
        String probe = id.matches("probe-[a-f0-9]{32}") ? id : null;
        if (business && relay!=null) return output -> relay.open(probe,request.pairing(),output);
        BusinessEpoch epoch = business && recoverBusiness
                ? new BusinessEpoch(java.nio.file.Path.of("direct-business.ready")) : null;
        boolean standby = request.pairing() != null && request.pairing().startsWith("s-");
        return output -> new ActiveCallPeer(business ? 15980 : port, request.calledNumber(), probe, request.translationLanguages(),
                request.recordPeer() && !standby && !business, output, business ? null : managed, request.pairing(),protectedSeat,epoch,tracing.incoming(request.callId()));
    }
}
