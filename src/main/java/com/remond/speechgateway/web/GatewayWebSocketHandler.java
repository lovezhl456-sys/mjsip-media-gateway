package com.remond.speechgateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.AudioFrameCodec;
import com.remond.speechgateway.protocol.ControlEvent;
import com.remond.speechgateway.protocol.ErrorEvent;
import com.remond.speechgateway.protocol.InterruptEvent;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

@Component
public class GatewayWebSocketHandler extends BinaryWebSocketHandler {

    private static final String CONNECTION_ATTRIBUTE = "gateway.connection";

    private final SessionManager sessions;
    private final ObjectMapper objectMapper;

    public GatewayWebSocketHandler(SessionManager sessions, ObjectMapper objectMapper) {
        this.sessions = sessions;
        this.objectMapper = SessionJson.strict(objectMapper);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
        String sessionId = extractSessionId(socket.getUri());
        GatewaySession gatewaySession = sessions.require(sessionId);
        AgentWebSocketConnection connection = new AgentWebSocketConnection(socket, gatewaySession, objectMapper);
        socket.getAttributes().put(CONNECTION_ATTRIBUTE, connection);
        if (!socket.isOpen() || connection.isClosed()) {
            return;
        }
        if (!gatewaySession.attach(connection)) {
            connection.closedByPeer();
            socket.close(CloseStatus.POLICY_VIOLATION.withReason(gatewaySession.muted()
                    ? "media direction muted" : "media client already attached"));
            return;
        }
        if (!socket.isOpen() || connection.isClosed()) {
            gatewaySession.detach(connection);
        }
        connection.start();
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
        AgentWebSocketConnection connection = requireConnection(socket);
        try {
            ByteBuffer payload = message.getPayload();
            byte[] encoded = new byte[payload.remaining()];
            payload.get(encoded);
            AudioFrame frame = AudioFrameCodec.decode(encoded);
            connection.session().acceptAgentAudio(connection, frame);
        } catch (RuntimeException error) {
            sendError(connection, error.getMessage());
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        AgentWebSocketConnection connection = requireConnection(socket);
        try {
            var body = objectMapper.readTree(message.getPayload());
            if (connection.isCapture() && "capture_stop".equals(body.path("type").asText())) {
                connection.close("capture stopped");
                return;
            }
            if (body.has("generation") && (!body.path("generation").isIntegralNumber()
                    || body.path("generation").asLong() <= 0)) {
                throw new IllegalArgumentException("generation 必须为正整数");
            }
            ControlEvent event = objectMapper.treeToValue(body, ControlEvent.class);
            if (!(event instanceof InterruptEvent interrupt)) {
                throw new IllegalArgumentException("Agent 文本消息只接受 interrupt");
            }
            connection.session().interruptFromAgent(connection, interrupt.generation(), interrupt.reason());
        } catch (IOException invalid) {
            sendError(connection, "interrupt 消息格式错误");
        } catch (RuntimeException error) {
            sendError(connection, error.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        if (socket.getAttributes().get(CONNECTION_ATTRIBUTE) instanceof AgentWebSocketConnection connection) {
            connection.closedByPeer();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable exception) throws Exception {
        afterConnectionClosed(socket, CloseStatus.SERVER_ERROR);
        if (socket.isOpen()) {
            socket.close(CloseStatus.SERVER_ERROR);
        }
    }

    private AgentWebSocketConnection requireConnection(WebSocketSession socket) {
        if (socket.getAttributes().get(CONNECTION_ATTRIBUTE) instanceof AgentWebSocketConnection connection) {
            return connection;
        }
        throw new IllegalStateException("WebSocket 尚未关联语音会话");
    }

    private void sendError(AgentWebSocketConnection connection, String message) {
        connection.sendControl(new ErrorEvent(message == null ? "unknown error" : message));
    }

    static String extractSessionId(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("WebSocket URI 为空");
        }
        String path = uri.getPath();
        String prefix = "/v1/sessions/";
        String suffix = "/media";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) {
            throw new IllegalArgumentException("WebSocket 路径非法");
        }
        String id = path.substring(prefix.length(), path.length() - suffix.length());
        if (id.isBlank() || id.contains("/")) {
            throw new IllegalArgumentException("session id 非法");
        }
        return id;
    }
}
