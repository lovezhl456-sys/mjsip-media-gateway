package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** 逐路串行发送，确保 playing 与采样的相对顺序。拥塞时显式失败，不能无声丢帧。 */
final class AtdSocket implements WebSocket.Listener {
    private final ObjectMapper json;
    private final Consumer<JsonNode> onEvent;
    private final Runnable onFailure, connected;
    private final ArrayDeque<Object> pending = new ArrayDeque<>();
    private final StringBuilder incoming = new StringBuilder();
    private WebSocket socket;
    private boolean sending, awaitingProtocol;
    private boolean closed;

    AtdSocket(HttpClient http, ObjectMapper json, URI uri, Consumer<JsonNode> onEvent, Runnable connected, Runnable onFailure) {
        this(json,onEvent,connected,onFailure,false);
        connect(http,uri);
    }

    AtdSocket(ObjectMapper json, Consumer<JsonNode> onEvent, Runnable connected, Runnable onFailure,
              boolean awaitingProtocol) {
        this.awaitingProtocol=awaitingProtocol;
        this.json = json;
        this.onEvent = onEvent;
        this.onFailure = onFailure;
        this.connected = connected;
    }

    void connect(HttpClient http, URI uri) {
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(4)).buildAsync(uri, this)
                .whenComplete((ws, failure) -> { if (failure != null) fail(); });
    }

    @Override public synchronized void onOpen(WebSocket opened) {
        if (closed) { opened.abort(); return; }
        socket = opened;
        connected.run();
        socket.request(1);
        pump();
    }

    synchronized void send(Object item) {
        if (closed) return;
        if (pending.size() >= 150) { fail(); return; }
        pending.addLast(item);
        pump();
    }

    // 双路可以先接通。协议确认前只在本通有界缓存中保留帧，不能把音频发给错误的服务。
    synchronized void accepted() {
        awaitingProtocol=false;
        pump();
    }

    private void pump() {
        if (awaitingProtocol || socket == null || sending || closed || pending.isEmpty()) return;
        sending = true;
        Object next = pending.removeFirst();
        try {
            var request = next instanceof byte[] pcm
                    ? socket.sendBinary(ByteBuffer.wrap(pcm), true)
                    : socket.sendText(json.writeValueAsString(next), true);
            request.orTimeout(2, java.util.concurrent.TimeUnit.SECONDS).whenComplete((ok, failure) -> {
                synchronized (this) {
                    sending = false;
                    if (failure == null) pump(); else fail();
                }
            });
        } catch (Exception failure) { fail(); }
    }

    @Override public CompletionStage<?> onText(WebSocket source, CharSequence data, boolean last) {
        try {
            if (incoming.length()+data.length() > 2_000_000) throw new IllegalArgumentException();
            incoming.append(data);
            if (last) {
                var parsed = json.readTree(incoming.toString());
                incoming.setLength(0);
                if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException();
                onEvent.accept(parsed);
            }
            source.request(1);
        } catch (Exception failure) { fail(); }
        return null;
    }

    @Override public CompletionStage<?> onBinary(WebSocket source, ByteBuffer data, boolean last) {
        fail();
        return null;
    }

    @Override public CompletionStage<?> onClose(WebSocket source, int code, String reason) {
        fail();
        return null;
    }

    @Override public void onError(WebSocket source, Throwable failure) { fail(); }

    private synchronized void fail() {
        if (closed) return;
        close();
        onFailure.run();
    }

    synchronized void close() {
        closed = true;
        pending.clear();
        if (socket != null) socket.abort();
    }
}
