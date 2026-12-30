package com.remond.speechgateway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.media.MediaRuntimePort;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.service.AgentMediaConnection;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SpeechPipeline;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

class GatewayWebSocketHandlerTest {

    @Test
    void closeDuringAttachDoesNotLeaveAGhostConnection() throws Exception {
        SessionManager sessions = mock(SessionManager.class);
        GatewaySession gatewaySession = mock(GatewaySession.class);
        WebSocketSession socket = mock(WebSocketSession.class);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        GatewayWebSocketHandler handler = new GatewayWebSocketHandler(sessions, new ObjectMapper());

        when(socket.getUri()).thenReturn(URI.create("ws://127.0.0.1/v1/sessions/session-1/media"));
        when(socket.getAttributes()).thenReturn(attributes);
        when(socket.isOpen()).thenReturn(true);
        when(sessions.require("session-1")).thenReturn(gatewaySession);
        when(gatewaySession.attach(any())).thenAnswer(invocation -> {
            handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
            return true;
        });

        handler.afterConnectionEstablished(socket);

        ArgumentCaptor<AgentMediaConnection> connection = ArgumentCaptor.forClass(AgentMediaConnection.class);
        verify(gatewaySession).attach(connection.capture());
        // 关闭回调先做一次无害 detach；attach 返回后必须再复核并 detach，才能覆盖竞态窗口。
        verify(gatewaySession, times(2)).detach(connection.getValue());
    }

    @Test
    void blockedAudioWriteDoesNotDelayInterruptOrSessionClose() throws Exception {
        MediaRuntimePort runtime = mock(MediaRuntimePort.class);
        MediaSessionPort media = mock(MediaSessionPort.class);
        when(media.callbacksStopped()).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        when(runtime.open(any())).thenReturn(media);
        AtomicReference<Consumer<PcmPacket>> pcmListener = new AtomicReference<>();
        doAnswer(invocation -> {
            pcmListener.set(invocation.getArgument(0));
            return null;
        }).when(media).setPcmListener(any());
        SessionManager sessions = new SessionManager(runtime, new SpeechPipeline(List.of(), List.of(), List.of()),
                new GatewayProperties(null, null, null), new SimpleMeterRegistry());
        GatewaySession session = sessions.create(new SessionCreateCommand("slow-agent", "", "127.0.0.1:19000",
                Codec.PCMU, 8000, ""));
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getUri()).thenReturn(URI.create("ws://127.0.0.1/v1/sessions/slow-agent/media"));
        when(socket.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        when(socket.isOpen()).thenReturn(true);
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch unblockWrite = new CountDownLatch(1);
        CountDownLatch transportClosed = new CountDownLatch(1);
        doAnswer(invocation -> {
            writeEntered.countDown();
            unblockWrite.await();
            return null;
        }).when(socket).sendMessage(any(BinaryMessage.class));
        doAnswer(invocation -> {
            transportClosed.countDown();
            return null;
        }).when(socket).close(any(CloseStatus.class));
        var calls = Executors.newFixedThreadPool(2);
        try {
            new GatewayWebSocketHandler(sessions, new ObjectMapper()).afterConnectionEstablished(socket);
            var input = calls.submit(() -> pcmListener.get().accept(new PcmPacket(new byte[320], 8000, 0)));
            assertThat(writeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(calls.submit(() -> session.interrupt(0, "barge-in")).get(2, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(calls.submit(() -> sessions.close(session.id())).get(2, TimeUnit.SECONDS)).isTrue();
            input.get(2, TimeUnit.SECONDS);
            verify(media).close();
            assertThat(sessions.find(session.id())).isEmpty();
            assertThat(transportClosed.getCount()).isEqualTo(1);
            unblockWrite.countDown();
            assertThat(transportClosed.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            unblockWrite.countDown();
            calls.shutdownNow();
            sessions.closeAll();
        }
    }
}
