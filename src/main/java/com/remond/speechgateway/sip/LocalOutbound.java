package com.remond.speechgateway.sip;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 面向登记分机和静态中继的迟发 offer 回环呼叫。 */
@Component
@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")
public final class LocalOutbound {
    private final DirectDirectory directory;
    private final GatewayProperties properties;
    private final SipRoutingProperties routes;
    private final SessionManager sessions;

    public LocalOutbound(DirectDirectory directory, GatewayProperties properties,
            SipRoutingProperties routes, SessionManager sessions) {
        this.directory = directory;
        this.properties = properties;
        this.routes = routes;
        this.sessions = sessions;
    }

    public String run(String number, String route, BooleanSupplier cancelled, Consumer<GatewaySession> connected)
            throws Exception {
        return run(number,route,cancelled,connected,CallTrace.Leg.OFF);
    }

    public String run(String number,String route,BooleanSupplier cancelled,Consumer<GatewaySession> connected,
            CallTrace.Leg trace) throws Exception {
        int port = directory.port(number);
        if (port < 0 || cancelled.getAsBoolean()) return "offline";
        try (var socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(80);
            var leg = new Leg(socket, number, port);
            leg.trace=trace;
            trace.bind(leg.call,"udp");
            return leg.dial(route, cancelled, connected);
        }
    }

    private final class Leg extends LoopbackDialog {
        Leg(DatagramSocket socket, String number, int port) {
            super(socket, number, port);
        }

        String dial(String route, BooleanSupplier cancelled, Consumer<GatewaySession> connected) throws Exception {
            Reply result = invite("", "", cancelled, 5000);
            var m = result.answer();
            if (m == null) return result.failure();
            SessionManager.Setup setup = null;
            boolean remoteEnded = false;
            try {
                if (result.failure() != null || cancelled.getAsBoolean()) return "cancelled";
                if (!m.hasBody() || !"application/sdp".equalsIgnoreCase(m.getBodyType())
                        || !m.hasContactHeader() || !uri.equals(m.getContactHeader().getNameAddress().getAddress().toString())) {
                    return "invalid_offer";
                }
                var config = routes.routes().get(route);
                int rate = config.sampleRate() == null ? properties.agent().sampleRate() : config.sampleRate();
                var command = SipUdpServer.mediaOffer(call, null, m.getBody(), null, route, rate, config.uplinkDenoise());
                if (!command.remoteRtpAddress().startsWith("127.0.0.1:")) return "invalid_media_address";
                setup = sessions.beginSipSession(command);
                GatewaySession s = setup.completion().toCompletableFuture().get(2, TimeUnit.SECONDS);
                ack = request("ACK", "-ack", s.sdpAnswer());
                send(ack);
                if (cancelled.getAsBoolean()) return "cancelled";
                s.onSipAnswered(Boolean.TRUE.equals(config.idleKeepalive()));
                connected.accept(s);
                int timeout = config.rtpTimeoutSeconds() == null
                        ? properties.media().rtpTimeoutSeconds() : config.rtpTimeoutSeconds();
                long packets = 0, mediaAt = now();
                while (!cancelled.getAsBoolean() && s.isActive() && !s.hangupRequested()) {
                    if (s.speechStatus().state() == SpeechStatus.State.UNAVAILABLE) return "backend_failed";
                    if (packets != s.receivedRtpPackets()) {
                        packets = s.receivedRtpPackets();
                        mediaAt = now();
                    }
                    if (now() - mediaAt >= timeout * 1000L) return "media_timeout";
                    var incoming = receive();
                    if (incoming == null) continue;
                    if (incoming.isRequest()) {
                        acceptBye(incoming);
                        remoteEnded = true;
                        return "peer_hangup";
                    }
                    repeatAck(incoming);
                }
                return "local_hangup";
            } finally {
                if (setup != null) setup.cancel();
                if (!remoteEnded) hangup();
            }
        }
    }
}
