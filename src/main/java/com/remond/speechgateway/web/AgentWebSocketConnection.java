package com.remond.speechgateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.AudioFrameCodec;
import com.remond.speechgateway.protocol.ControlEvent;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.service.AgentMediaConnection;
import com.remond.speechgateway.service.GatewaySession;
import java.io.IOException;
import java.util.ArrayDeque;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/** One bounded, ordered writer. Media and signaling threads only enqueue messages. */
final class AgentWebSocketConnection implements AgentMediaConnection {

    private static final int MAX_QUEUED_MESSAGES = 50;

    private final WebSocketSession socket;
    private final GatewaySession session;
    private final ObjectMapper json;
    private final ArrayDeque<WebSocketMessage<?>> mailbox = new ArrayDeque<>();
    private final Thread writer;
    private boolean stopped;
    private CloseStatus closeStatus;
    private boolean lostAudio;
    private final boolean capture;
    private long drainDeadline;

    AgentWebSocketConnection(WebSocketSession socket, GatewaySession session, ObjectMapper json) {
        this.socket = socket;
        var uri = socket.getUri();
        capture = uri != null && "capture=1".equals(uri.getQuery());
        this.session = session;
        this.json = json;
        writer = new Thread(this::writeMessages, "gateway-agent-websocket");
        writer.setDaemon(true);
    }

    void start() {
        writer.start();
    }

    GatewaySession session() {
        return session;
    }

    @Override
    public void sendAudio(AudioFrame frame) {
        enqueue(new BinaryMessage(AudioFrameCodec.encode(frame)), false);
    }

    @Override
    public void sendControl(ControlEvent event) {
        try {
            enqueue(new TextMessage(json.writeValueAsString(event)), event instanceof GenerationChangedEvent);
        } catch (IOException error) {
            stop(CloseStatus.SERVER_ERROR.withReason("control serialization failed"));
        }
    }

    private void enqueue(WebSocketMessage<?> message, boolean discardAudio) {
        synchronized (mailbox) {
            if (stopped) {
                return;
            }
            if (discardAudio) {
                lostAudio |= mailbox.removeIf(BinaryMessage.class::isInstance);
            }
            if (mailbox.size() < MAX_QUEUED_MESSAGES || discardOldestAudio()) {
                mailbox.addLast(message);
                mailbox.notifyAll();
                return;
            }
            if (message instanceof BinaryMessage) {
                lostAudio = true;
                return;
            }
            stopLocked(CloseStatus.SESSION_NOT_RELIABLE.withReason("media control queue full"));
        }
        session.detach(this);
    }

    private boolean discardOldestAudio() {
        var messages = mailbox.iterator();
        while (messages.hasNext()) {
            if (messages.next() instanceof BinaryMessage) {
                messages.remove();
                lostAudio = true;
                return true;
            }
        }
        return false;
    }

    private WebSocketMessage<?> take() throws InterruptedException {
        synchronized (mailbox) {
            while (!stopped && mailbox.isEmpty()) {
                mailbox.wait();
            }
            if (drainDeadline != 0 && !mailbox.isEmpty() && System.nanoTime() - drainDeadline >= 0) {
                stopLocked(CloseStatus.SERVER_ERROR.withReason("capture drain timed out"));
            }
            return mailbox.pollFirst();
        }
    }

    private void writeMessages() {
        try {
            WebSocketMessage<?> message;
            while ((message = take()) != null) {
                if (!socket.isOpen()) {
                    closedByPeer();
                    break;
                }
                socket.sendMessage(message);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            stop(CloseStatus.GOING_AWAY);
        } catch (IOException | RuntimeException error) {
            stop(CloseStatus.SERVER_ERROR.withReason("media write failed"));
        } finally {
            finishClose();
        }
    }

    @Override
    public void close(String reason) {
        if (!capture) {
            stop(CloseStatus.NORMAL.withReason(reason));
            return;
        }
        synchronized (mailbox) {
            if (stopped) return;
            stopped = true;
            closeStatus = lostAudio ? CloseStatus.SERVER_ERROR.withReason("capture lost audio")
                    : CloseStatus.NORMAL.withReason("capture complete");
            drainDeadline = System.nanoTime() + 1_000_000_000L;
            mailbox.notifyAll();
        }
        java.util.concurrent.CompletableFuture.delayedExecutor(1, java.util.concurrent.TimeUnit.SECONDS)
                .execute(this::expireCapture);
        session.detach(this);
    }

    private void expireCapture() {
        synchronized (mailbox) {
            if (drainDeadline == 0) return;
            stopLocked(CloseStatus.SERVER_ERROR.withReason("capture drain timed out"));
        }
        finishClose();
    }

    boolean isCapture() {
        return capture;
    }

    boolean isClosed() {
        synchronized (mailbox) {
            return stopped;
        }
    }

    void closedByPeer() {
        synchronized (mailbox) {
            stopLocked(null);
        }
        session.detach(this);
    }

    private void stop(CloseStatus status) {
        synchronized (mailbox) {
            if (stopped && drainDeadline == 0) return;
            stopLocked(status);
        }
        session.detach(this);
    }

    private void stopLocked(CloseStatus status) {
        stopped = true;
        closeStatus = status;
        drainDeadline = 0;
        mailbox.clear();
        mailbox.notifyAll();
    }

    private void finishClose() {
        CloseStatus status;
        synchronized (mailbox) {
            status = closeStatus;
            closeStatus = null;
            drainDeadline = 0;
        }
        if (status != null && socket.isOpen()) {
            try {
                socket.close(status);
            } catch (IOException ignored) {
                // The connection is already detached.
            }
        }
    }
}
