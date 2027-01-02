package com.remond.speechgateway.direct;

import com.remond.speechgateway.routing.DirectPolicy;
import com.remond.speechgateway.sip.ManagedPeer;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SessionSetupException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.mjsip.sip.message.SipMessage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** SIP over WS 的被叫端。每个连接一个对话，跨连接共用电话的 SessionManager。 */
@RestController
@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")
public final class BrowserSip extends TextWebSocketHandler implements WebSocketConfigurer, SubProtocolCapable {
    @Autowired(required = false)
    private CallControl control;
    @Autowired(required = false)
    private ManagedPeer peer;

    private final SessionManager sessions;
    private final GatewayProperties properties;
    private final DirectPolicy policy;
    private final Map<String, Dialog> active = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private final AtomicLong released = new AtomicLong();

    public BrowserSip(SessionManager sessions, GatewayProperties properties, DirectPolicy policy) {
        this.sessions = sessions;
        this.properties = properties;
        this.policy = policy;
        timer.scheduleWithFixedDelay(() -> active.values().forEach(this::watch), 30, 30, TimeUnit.MILLISECONDS);
    }

    @Override public List<String> getSubProtocols() { return List.of("sip"); }

    /** 浏览器直连 SIP，协商 sip 子协议。两个地址进入同一处理器，来源须在配置名单中。 */
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/direct/sip", "/mjsip-call-test/sip")
                .setAllowedOrigins(policy.origins().toArray(String[]::new));
    }

    /** 读取直连服务能力与坐席状态。仅在启用直连时注册。 */
    @GetMapping("/direct/status")
    public Map<String, Object> status() {
        Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
        if (policy.partner() > 0) {
            snapshot.put("partnerPort", policy.partner());
            snapshot.put("pairGroup", policy.group());
            if (!policy.instance().isEmpty()) {
                snapshot.put("pairInstance", policy.instance());
                snapshot.put("partnerInstance", policy.partnerInstance());
                if (policy.protectedSeat()) {
                    snapshot.put("protectedSeat",true);
                    snapshot.put("seatRearm",true);
                    if (policy.recoverBusiness()) snapshot.put("businessRescue",true);
                    if (com.remond.speechgateway.media.local.LocalDownlink.hot() || policy.relay()) snapshot.put("hotAudio",true);
                }
            }
        }
        snapshot.put("ice",policy.ice().capabilities());
        snapshot.put("collectorPort", policy.collectorPort());
        snapshot.put("assistance", control != null && !control.assistanceSeat().isEmpty());
        if (control != null && control.assistanceSeats()>1) snapshot.put("assistanceSeats",control.assistanceSeats());
        snapshot.put("routes", policy.browserRoutes().stream().filter(policy::available)
                .filter(n -> peer == null || peer.available(n)).sorted().toList());
        snapshot.put("accepting", sessions.isRunning() && sessions.hasAdmissionCapacity());
        snapshot.put("busy", !active.isEmpty());
        snapshot.put("browserCalls", active.size());
        snapshot.put("released", released.get());
        snapshot.put("freeMediaSlots", sessions.availableMediaSlots());
        snapshot.put("atdCapacity", policy.atdCapacity());
        return snapshot;
    }

    // 仅凭本通 INVITE 的随机口令控制自身，不向拨测页开放管理员或跨话路控制权。
    /** 用当前通话授权查询状态、加入或离开协助，受保护坐席可处理预约和恢复。可按 after 等待状态变化。 */
    @PostMapping("/direct/help/{action}")
    public Object assist(@RequestHeader("Authorization") String bearer, @PathVariable String action,
            @RequestParam(value="after", required=false) String after,
            @RequestParam(value="reservation", required=false) String reservation,
            @RequestParam(value="instance", required=false) String instance) {
        boolean agent = policy.protectedSeat() && List.of("seat-next","seat-state","seat-failed").contains(action);
        boolean restore = policy.protectedSeat() && "restore".equals(action);
        boolean reserve = ("reserve".equals(action) || "reserve-next".equals(action)) && policy.protectedSeat();
        boolean check = policy.recoverBusiness() && "service".equals(action);
        if (control == null || (!check && !reserve && !agent && !restore && !List.of("join", "leave", "status").contains(action))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        for (var d : active.values()) {
            if (bearer.equals(agent ? d.seatOwner : d.owner)) {
                synchronized (d.ws) {
                    if (d.answered && active.get(d.ws.getId()) == d && d.session.answered()) {
                        if (check) {
                            if (d.rescue==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                            return Map.of("lost",d.rescue.lost());
                        }
                        if (agent) return control.replacement(d.session,action,instance);
                        if (restore) return control.restore(d.session,reservation,instance);
                        if ("status".equals(action) && after != null) return control.observe(d.session, after);
                        var pair = d.request.getHeader("X-Direct-Pair");
                        String identity = pair == null ? null : pair.getValue().trim().substring(2);
                        var view = control.assist(d.session, action, identity, reservation);
                        if (reserve) return Map.of("state",view.state(),"reservation",view.id());
                        if ("status".equals(action) && "bridged".equals(view.state())) {
                            var failed = control.failedReplacement(d.session);
                            if (failed != null) return Map.of("state",view.state(),"failedInstance",failed);
                        }
                        return Map.of("state", view.state());
                    }
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    @Override public void afterConnectionEstablished(WebSocketSession ws) throws IOException {
        if (!"sip".equals(ws.getAcceptedProtocol()) || ws.getHandshakeHeaders().getOrigin() == null
                || !policy.origins().contains(ws.getHandshakeHeaders().getOrigin())
                || ws.getRemoteAddress() == null || !ws.getRemoteAddress().getAddress().isLoopbackAddress()) {
            ws.close(CloseStatus.POLICY_VIOLATION);
        }
    }

    private static String response(SipMessage r, String code, String tag, String body) {
        var to = r.getToHeader();
        String target = to.getValue() + (to.hasTag() || tag.isEmpty() ? "" : ";tag=" + tag);
        return "SIP/2.0 " + code + "\r\nVia: " + r.getViaHeader().getValue()
                + "\r\nFrom: " + r.getFromHeader().getValue() + "\r\nTo: " + target
                + "\r\nCall-ID: " + r.getCallIdHeader().getCallId() + "\r\nCSeq: " + r.getCSeqHeader().getValue()
                + "\r\nAllow: INVITE, ACK, CANCEL, BYE, OPTIONS\r\n"
                + (body.isEmpty() ? "" : "Contact: <sip:callee@127.0.0.1;transport=ws>\r\nContent-Type: application/sdp\r\n")
                + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
    }

    private void write(WebSocketSession ws,String data) throws IOException {
        ws.sendMessage(new TextMessage(data));
        sessions.tracing().text("webrtc","out",data);
    }

    private void send(WebSocketSession ws, SipMessage r, String code, String tag) throws IOException {
        write(ws,response(r, code, tag, ""));
    }

    private void endDialog(Dialog d) throws IOException {
        if (!d.answered || !d.request.hasContactHeader()) {
            d.ws.close(CloseStatus.SESSION_NOT_RELIABLE);
            return;
        }
        // 沿同一 WS 连接通知浏览器，不从 Contact 发起任何新连接。
        var dest = d.request.getContactHeader().getNameAddress().getAddress();
        String bye = "BYE " + dest + " SIP/2.0\r\nVia: SIP/2.0/WS 127.0.0.1;branch=z9hG4bK" + UUID.randomUUID()
                + "\r\nFrom: " + d.request.getToHeader().getValue() + ";tag=" + d.tag
                + "\r\nTo: " + d.request.getFromHeader().getValue() + "\r\nCall-ID: " + d.id
                + "\r\nCSeq: 1 BYE\r\nMax-Forwards: 1\r\nContent-Length: 0\r\n\r\n";
        write(d.ws,bye);
    }

    @Override protected void handleTextMessage(WebSocketSession ws, TextMessage message) throws IOException {
        if (message.getPayload().isBlank()) return;
        synchronized (ws) {
            try {
                handle(ws, new SipMessage(message.getPayload()));
            } catch (RuntimeException | IOException error) {
                release(active.get(ws.getId()));
                ws.close(CloseStatus.BAD_DATA);
            }
        }
    }

    private void handle(WebSocketSession ws, SipMessage r) throws IOException {
        sessions.tracing().signal("webrtc","in",r);
        if (!r.isRequest()) return;
        var method = r.getRequestLine().getMethod();
        var id = r.getCallIdHeader().getCallId();
        var from = r.getFromHeader().getTag();
        long seq = r.getCSeqHeader().getSequenceNumber();
        if (id == null || id.isBlank() || from == null || !method.equals(r.getCSeqHeader().getMethod())) {
            throw new IllegalArgumentException();
        }
        String tag = UUID.randomUUID().toString();
        Dialog d = active.get(ws.getId());
        boolean matches = d != null && d.id.equals(id) && d.remote.equals(from);
        boolean inDialog = matches && d.tag.equals(r.getToHeader().getTag());
        switch (method) {
            case "OPTIONS" -> send(ws, r, "200 OK", tag);
            case "INVITE" -> {
                if (r.getToHeader().hasTag()) send(ws, r, "488 No Reinvite", tag);
                else if (matches && d.seq == seq) write(ws,d.response);
                else if (d != null) send(ws, r, "486 Busy Here", tag);
                else invite(ws, r, id, from, seq, tag);
            }
            case "ACK" -> {
                if (inDialog && seq == d.seq && d.sent && !d.answered) {
                    d.answered = true;
                    d.mediaAt = System.nanoTime();
                    d.session.onSipAnswered(d.route.idleKeepalive() == null
                            ? properties.media().idleKeepalive() : d.route.idleKeepalive());
                }
            }
            case "CANCEL" -> {
                if (matches && seq == d.seq && !d.sent && r.getViaHeader().hasBranch()
                        && r.getViaHeader().getBranch().equals(d.request.getViaHeader().getBranch())) {
                    send(ws, r, "200 OK", d.tag);
                    send(ws, d.request, "487 Request Terminated", d.tag);
                    release(d);
                } else send(ws, r, "481 No Pending Invite", tag);
            }
            case "BYE" -> {
                if (inDialog && d.sent && seq > d.seq) {
                    send(ws, r, "200 OK", d.tag);
                    release(d);
                } else send(ws, r, "481 No Dialog", tag);
            }
            default -> send(ws, r, "405 Method Not Allowed", tag);
        }
    }

    private void invite(WebSocketSession ws, SipMessage r, String id, String from, long seq, String tag) throws IOException {
        var address = r.getRequestLine().getAddress();
        String number = address.isSipURI() ? address.toSipURI().getUserName() : null;
        if (!policy.available(number) || (peer != null && !peer.available(number))) {
            send(ws, r, "503 Service Unavailable", tag);
            return;
        }
        var claim = r.getHeader("X-Direct-Pickup");
        String ticket = claim == null ? null : claim.getValue().trim();
        var pickup = ticket != null && control != null ? control.pickup(number, ticket) : null;
        if (ticket != null && pickup == null) {
            send(ws, r, "403 Forbidden", tag);
            return;
        }
        var route = pickup == null ? policy.route(number) : pickup.config();
        if (route == null) {
            send(ws, r, "404 No Route", tag);
            return;
        }
        var mediaPolicy=sessions.mediaPolicy(pickup==null?number:pickup.number(),"webrtc");
        WebRtcOffer offer;
        TranslationLanguages languages;
        try {
            var selection = r.getHeader("X-Mjsip-Translation");
            languages = selection == null || selection.getValue().isBlank()
                    ? null : TranslationLanguages.fromSipHeader(selection.getValue());
            if (!r.hasBody() || !"application/sdp".equalsIgnoreCase(r.getBodyType())) throw new IllegalArgumentException();
            offer = WebRtcOffer.parse(r.getStringBody(), policy.certificate(), policy.key(),
                    mediaPolicy==null || mediaPolicy.effective().extended()).withCandidate(policy.ice().candidate());
        } catch (IllegalArgumentException error) {
            send(ws, r, "488 Not Acceptable Here", tag);
            return;
        }
        var probe = r.getHeader("X-Mjsip-Probe");
        String name = probe == null ? "" : probe.getValue().trim();
        var ticketHeader = r.getHeader("X-Direct-Pair");
        String pairing = ticketHeader == null ? null : ticketHeader.getValue().trim();
        if (pairing != null && (policy.partner() == 0 || !pairing.matches("[ps]-[0-9a-f]{32}")
                || pickup != null || !name.matches("probe-[a-f0-9]{32}"))) {
            send(ws, r, "403 Pairing Not Available", tag);
            return;
        }
        var recording = r.getHeader("X-Active-Call-Record");
        if (recording == null && policy.collectorPort() == 19391) recording = r.getHeader("X-Mjsip-Record");
        boolean recordPeer = recording != null && "yes".equals(recording.getValue().trim())
                && name.matches("probe-[a-f0-9]{32}");
        var speech = new SessionCreateCommand.SpeechRoute(pickup == null ? number : pickup.number(),
                route.sampleRate() == null ? properties.agent().sampleRate() : route.sampleRate(),
                languages, route.uplinkDenoise());
        var command = SessionCreateCommand.webRtc(name.matches("probe-[a-f0-9]{32}") ? name : null, id,
                offer, speech, recordPeer, pairing).withPolicy(mediaPolicy);
        String trying = response(r, "100 Trying", "", "");
        write(ws,trying);
        try {
            var setup = sessions.beginSipSession(command);
            var d = new Dialog(ws, r, id, from, seq, tag, route, setup, trying);
            if (policy.recoverBusiness() && control!=null && d.owner!=null && "9989".equals(number))
                d.rescue=new BusinessRescue();
            if (pickup != null && !control.bind(number, ticket, setup)) {
                setup.cancel();
                send(ws, r, "403 Expired Pickup", tag);
                return;
            }
            active.put(ws.getId(), d);
            // 就绪即应答，不让瞬时就绪的线路等待下一个巡检周期。
            setup.completion().whenComplete((s, e) -> {
                d.session = s;
                d.failed = e != null;
                if (!timer.isShutdown()) timer.execute(() -> watch(d));
            });
        } catch (SessionSetupException error) {
            send(ws, r, error.reason().endsWith("_capacity") ? "486 Busy Here" : "503 Unavailable", tag);
        } catch (IllegalStateException error) {
            send(ws, r, "482 Loop Detected", tag);
        }
    }

    private void watch(Dialog d) {
        synchronized (d.ws) {
            if (active.get(d.ws.getId()) != d) return;
            try {
                long now = System.nanoTime();
                if (!d.sent) {
                    var s = d.session;
                    if (d.failed || now >= d.deadline || (s != null && (!s.isActive()
                            || s.speechStatus().state() == SpeechStatus.State.UNAVAILABLE))) {
                        send(d.ws, d.request, "503 Unavailable", d.tag);
                        release(d);
                    } else if (s != null && s.speechStatus().state() != SpeechStatus.State.CONNECTING) {
                        d.response = response(d.request, "200 OK", d.tag, s.sdpAnswer());
                        write(d.ws,d.response);
                        d.sent = true;
                        d.deadline = now + TimeUnit.SECONDS.toNanos(6);
                    }
                    return;
                }
                long packets = d.session.receivedRtpPackets();
                if (packets != d.packets) {
                    d.packets = packets;
                    d.mediaAt = now;
                }
                int timeout = d.route.rtpTimeoutSeconds() == null
                        ? properties.media().rtpTimeoutSeconds() : d.route.rtpTimeoutSeconds();
                var status=d.session.speechStatus();
                boolean unavailable=status.state()==SpeechStatus.State.UNAVAILABLE;
                if (unavailable && d.answered && d.rescue!=null)
                    unavailable=d.rescue.expired(status,now,control.assisting(d.session));
                if (!d.session.isActive() || d.session.hangupRequested() || unavailable
                        || (!d.answered && now >= d.deadline)
                        || (d.answered && now - d.mediaAt > TimeUnit.SECONDS.toNanos(timeout))) {
                    release(d);
                    endDialog(d);
                }
            } catch (RuntimeException | IOException error) {
                release(d);
                try { d.ws.close(CloseStatus.SERVER_ERROR); } catch (IOException ignored) {}
            }
        }
    }

    private void release(Dialog d) {
        if (d != null && active.remove(d.ws.getId(), d)) {
            d.setup.cancel();
            d.setup.released().thenRun(released::incrementAndGet);
        }
    }

    @Override public void afterConnectionClosed(WebSocketSession ws, CloseStatus ignored) {
        synchronized (ws) { release(active.get(ws.getId())); }
    }

    @jakarta.annotation.PreDestroy public void shutdown() {
        timer.shutdownNow();
        active.values().forEach(d -> { synchronized (d.ws) { release(d); } });
    }

    private final class Dialog {
        final WebSocketSession ws;
        final SipMessage request;
        final String id, remote, tag, owner, seatOwner;
        final long seq;
        final SipRoutingProperties.Route route;
        final SessionManager.Setup setup;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sessions.sipTimeoutMs());
        long packets, mediaAt;
        BusinessRescue rescue;
        boolean sent, answered;
        volatile boolean failed;
        volatile GatewaySession session;
        String response;

        Dialog(WebSocketSession ws, SipMessage request, String id, String remote, long seq, String tag,
                SipRoutingProperties.Route route, SessionManager.Setup setup, String trying) {
            this.ws = ws;
            this.request = request;
            var seat = request.getHeader("X-Direct-Seat-Link");
            seatOwner = policy.protectedSeat() && seat != null && request.getHeader("X-Direct-Pickup") != null
                    && SeatPass.validPair(seat.getValue().trim()) ? "Bearer " + seat.getValue().trim() : null;
            var key = request.getHeader("X-Direct-Help");
            owner = key != null && request.getHeader("X-Direct-Pickup") == null
                    && key.getValue().trim().matches("[a-f0-9]{32}") ? "Bearer " + key.getValue().trim() : null;
            this.id = id;
            this.remote = remote;
            this.seq = seq;
            this.tag = tag;
            this.route = route;
            this.setup = setup;
            this.response = trying;
        }
    }
}
