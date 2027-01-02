package com.remond.speechgateway.voicetest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.TelephoneSeat;
import com.remond.voicetest.MediaOffer;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

/** 只在本机语音测试入口显式启用。旧的 SIP 子协议和 Agent 二进制协议均不变。 */
@Component
@ConditionalOnProperty(name = "gateway.voice-test.enabled", havingValue = "true")
public final class VoiceTestSocket extends AbstractWebSocketHandler implements WebSocketConfigurer, SubProtocolCapable {
    private final ConcurrentHashMap<String, VoiceTestCall> calls = new ConcurrentHashMap<>();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("voice-test-watch").factory());
    private final VoiceTestCall.Services services;
    private final List<String> origins;

    public VoiceTestSocket(SessionManager manager, GatewayProperties properties, SipRoutingProperties routing,
            TelephoneSeat seat, ObjectMapper mapper, @Value("${gateway.voice-test.console-port:8080}") int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("console port");
        origins = List.of("http://127.0.0.1:" + port, "http://localhost:" + port);
        services = new VoiceTestCall.Services(manager, properties, routing, seat, mapper);
        clock.scheduleWithFixedDelay(this::poll, 20, 20, TimeUnit.MILLISECONDS);
    }

    @Override public List<String> getSubProtocols() { return List.of(MediaOffer.PROTOCOL); }
    /** 网页语音拨测，使用 voice-test.v1 子协议。在同一连接中传输信令和 G.711 音频。 */
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/v1/voice-test/ws")
                .setAllowedOrigins(origins.toArray(String[]::new))
                .setHandshakeHandler(new DefaultHandshakeHandler() {
                    @Override protected List<WebSocketExtension> filterRequestedExtensions(ServerHttpRequest request,
                            List<WebSocketExtension> requested, List<WebSocketExtension> supported) {
                        return List.of();
                    }
                });
    }

    @Override public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
        var peer = socket.getRemoteAddress();
        var host = socket.getHandshakeHeaders().getHost();
        var origin = socket.getHandshakeHeaders().getOrigin();
        if (peer == null || peer.isUnresolved() || !peer.getAddress().isLoopbackAddress()
                || host == null || !List.of("127.0.0.1", "localhost").contains(host.getHostString())
                || origin == null || !origins.contains(origin)
                || !MediaOffer.PROTOCOL.equals(socket.getAcceptedProtocol())
                || socket.getUri() == null || socket.getUri().getRawQuery() != null
                || !System.getenv().getOrDefault("MJSIP_ATD_TEST_PIN","").isBlank()) {
            socket.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        socket.setTextMessageSizeLimit(8192);
        socket.setBinaryMessageSizeLimit(com.remond.voicetest.RtpStream.SIZE);
        synchronized (calls) {
            if (!clock.isShutdown() && calls.size() < 8) {
                calls.put(socket.getId(), new VoiceTestCall(socket, services));
                return;
            }
        }
        socket.close(CloseStatus.SERVICE_OVERLOAD);
    }

    @Override protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        VoiceTestCall call = calls.get(socket.getId());
        if (call == null) return;
        try { call.text(message.getPayload()); }
        catch (RuntimeException | IOException invalid) { close(call, CloseStatus.BAD_DATA); }
    }

    @Override protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
        VoiceTestCall call = calls.get(socket.getId());
        if (call == null) return;
        try { call.audio(message.getPayload()); }
        catch (RuntimeException invalid) { close(call, CloseStatus.BAD_DATA); }
    }

    private void poll() {
        for (var call : calls.values()) {
            try {
                if (call.expired()) close(call, CloseStatus.NORMAL);
            } catch (RuntimeException error) {
                close(call, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        var call = calls.remove(socket.getId());
        if (call != null) call.close();
    }
    @Override public void handleTransportError(WebSocketSession socket, Throwable error) {
        var call = calls.get(socket.getId());
        if (call != null) close(call, CloseStatus.SERVER_ERROR);
    }

    private void close(VoiceTestCall call, CloseStatus status) {
        if (!calls.remove(call.socket().getId(),call)) return;
        call.close();
        // 慢客户端的 close 可能阻塞，不能占用所有通话共用的超时检查线程。
        Thread.startVirtualThread(() -> {
            try { call.socket().close(status); }
            catch (IOException ignored) { /* 会话已经释放 */ }
        });
    }

    @PreDestroy public void shutdown() {
        synchronized (calls) { clock.shutdownNow(); }
        calls.values().forEach(call -> close(call, CloseStatus.GOING_AWAY));
    }
}
