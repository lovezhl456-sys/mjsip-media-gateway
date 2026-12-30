package com.remond.speechgateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.AudioFrameCodec;
import com.remond.speechgateway.protocol.DtmfEvent;
import com.remond.speechgateway.protocol.GenerationChangedEvent;
import com.remond.speechgateway.protocol.SessionStartedEvent;
import com.remond.speechgateway.service.GatewaySession;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

class AgentWebSocketConnectionTest {

    private final GatewaySession session = mock(GatewaySession.class);
    private final WebSocketSession socket = mock(WebSocketSession.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AgentWebSocketConnection connection = new AgentWebSocketConnection(socket, session, json);
    private final LinkedBlockingQueue<WebSocketMessage<?>> writes = new LinkedBlockingQueue<>();
    private final CountDownLatch resumeWrites = new CountDownLatch(1);
    private final CountDownLatch closed = new CountDownLatch(1);

    @BeforeEach
    void holdFirstWrite() throws Exception {
        when(socket.isOpen()).thenReturn(true);
        doAnswer(invocation -> {
            WebSocketMessage<?> message = invocation.getArgument(0);
            writes.add(message);
            if (message instanceof TextMessage text && type(text).equals("session_started")) {
                resumeWrites.await();
            }
            return null;
        }).when(socket).sendMessage(any());
        doAnswer(invocation -> {
            closed.countDown();
            return null;
        }).when(socket).close(any(CloseStatus.class));
        connection.sendControl(new SessionStartedEvent("test", 1));
        connection.start();
        assertThat(type(next(TextMessage.class))).isEqualTo("session_started");
    }

    @AfterEach
    void finishWriter() throws Exception {
        connection.close("test complete");
        resumeWrites.countDown();
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void saturationEvictsOldestAudioAndKeepsControlInOrder() throws Exception {
        for (int sequence = 0; sequence < 60; sequence++) {
            connection.sendAudio(frame(1, sequence));
        }
        connection.sendControl(new DtmfEvent("test", 1, "5", 120));
        resumeWrites.countDown();

        for (int sequence = 11; sequence < 60; sequence++) {
            assertThat(nextAudio().sequence()).isEqualTo(sequence);
        }
        assertThat(type(next(TextMessage.class))).isEqualTo("dtmf");
    }

    @Test
    void interruptClearsQueuedOldAudioAndPreservesControlBeforeNewAudio() throws Exception {
        connection.sendAudio(frame(1, 1));
        connection.sendControl(new DtmfEvent("test", 1, "5", 120));
        connection.sendAudio(frame(1, 2));
        connection.sendControl(new GenerationChangedEvent("test", 2, "barge-in"));
        connection.sendAudio(frame(2, 3));
        resumeWrites.countDown();

        assertThat(type(next(TextMessage.class))).isEqualTo("dtmf");
        assertThat(type(next(TextMessage.class))).isEqualTo("generation_changed");
        assertThat(nextAudio().generation()).isEqualTo(2);
    }

    @Test
    void captureDrainsTheTailBeforeAcknowledgingCompletion() throws Exception {
        var captureSocket = mock(WebSocketSession.class);
        when(captureSocket.getUri()).thenReturn(java.net.URI.create("ws://localhost/media?capture=1"));
        when(captureSocket.isOpen()).thenReturn(true);
        var delivered = new java.util.concurrent.atomic.AtomicInteger();
        var complete = new CountDownLatch(1);
        doAnswer(invocation -> { delivered.incrementAndGet(); return null; })
                .when(captureSocket).sendMessage(any());
        doAnswer(invocation -> { complete.countDown(); return null; }).when(captureSocket).close(any());
        var capture = new AgentWebSocketConnection(captureSocket, session, json);
        for (int i = 0; i < 13; i++) capture.sendAudio(frame(1, i));
        capture.close("session closed");
        capture.start();
        assertThat(complete.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(delivered.get()).isEqualTo(13);
        verify(captureSocket).close(CloseStatus.NORMAL.withReason("capture complete"));
    }

    @Test
    void writeFailureDetachesAndClosesTransport() throws Exception {
        doThrow(new IOException("disconnected")).when(socket).sendMessage(any(BinaryMessage.class));
        connection.sendAudio(frame(1, 0));
        resumeWrites.countDown();

        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        verify(session).detach(connection);
        verify(socket).close(CloseStatus.SERVER_ERROR.withReason("media write failed"));
    }

    @Test
    void controlOverflowDetachesBeforeBlockedTransportCanClose() throws Exception {
        for (int i = 0; i < 51; i++) {
            connection.sendControl(new DtmfEvent("test", 1, "5", 120));
        }

        assertThat(connection.isClosed()).isTrue();
        verify(session).detach(connection);
        assertThat(closed.getCount()).isEqualTo(1);
        resumeWrites.countDown();
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        verify(socket).close(CloseStatus.SESSION_NOT_RELIABLE.withReason("media control queue full"));
    }

    private static AudioFrame frame(long generation, long sequence) {
        return new AudioFrame(AudioFrame.TYPE_INPUT_AUDIO, generation, sequence, 1, 8000, new byte[320]);
    }

    private AudioFrame nextAudio() throws InterruptedException {
        var data = next(BinaryMessage.class).getPayload();
        byte[] encoded = new byte[data.remaining()];
        data.get(encoded);
        return AudioFrameCodec.decode(encoded);
    }

    private String type(TextMessage message) throws IOException {
        return json.readTree(message.getPayload()).path("type").asText();
    }

    private <T extends WebSocketMessage<?>> T next(Class<T> type) throws InterruptedException {
        WebSocketMessage<?> message = writes.poll(2, TimeUnit.SECONDS);
        assertThat(message).isInstanceOf(type);
        return type.cast(message);
    }
}
