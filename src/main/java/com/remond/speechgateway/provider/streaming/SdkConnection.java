package com.remond.speechgateway.provider.streaming;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** An adapter for the SDKs' connection interfaces using the JDK's verified TLS transport. */
final class SdkConnection implements com.tencent.core.ws.Connection, com.alibaba.nls.client.transport.Connection,
        WebSocket.Listener {

    static final int MAX_BINARY = 192 * 1024;
    private static final int MAX_TEXT = 32 * 1024;
    private static final int ABNORMAL_CLOSURE = 1006;
    private final String id = UUID.randomUUID().toString();
    private final boolean pullAudio;
    private final Runnable opened;
    private final Consumer<String> message;
    private final Consumer<ByteBuffer> audio;
    private final BiConsumer<Integer, String> disconnected;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean audioPaused = new AtomicBoolean();
    private final StringBuilder text = new StringBuilder();
    private final ByteArrayOutputStream binary = new ByteArrayOutputStream();
    private volatile WebSocket socket;
    private volatile CompletableFuture<WebSocket> handshake;
    private CompletableFuture<WebSocket> writing;
    private long connectionMillis;

    SdkConnection(boolean pullAudio, Runnable opened, Consumer<String> message,
            Consumer<ByteBuffer> audio, BiConsumer<Integer, String> disconnected) {
        this.pullAudio = pullAudio;
        this.opened = opened;
        this.message = message;
        this.audio = audio;
        this.disconnected = disconnected;
    }

    void connect(HttpClient http, URI uri, Map<String, String> headers) throws Exception {
        if (closed.get()) {
            throw new IOException("Speech connection cancelled");
        }
        var builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        headers.forEach(builder::header);
        long start = System.nanoTime();
        var opening = builder.buildAsync(uri, this);
        handshake = opening;
        try {
            if (closed.get()) {
                throw new IOException("Speech connection cancelled");
            }
            WebSocket connected = opening.get(5, TimeUnit.SECONDS);
            if (closed.get()) {
                connected.abort();
                throw new IOException("Speech connection cancelled");
            }
            connectionMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        } catch (Exception error) {
            opening.cancel(true);
            close();
            throw error;
        }
    }

    @Override
    public void onOpen(WebSocket connected) {
        socket = connected;
        if (closed.get()) {
            connected.abort();
            return;
        }
        try {
            opened.run();
            connected.request(1);
        } catch (RuntimeException error) {
            fail();
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket source, CharSequence data, boolean last) {
        if (closed.get()) {
            return null;
        }
        if (data.length() > MAX_TEXT - text.length()) {
            fail();
            return null;
        }
        text.append(data);
        try {
            if (last) {
                String complete = text.toString();
                text.setLength(0);
                message.accept(complete);
            }
            source.request(1);
        } catch (RuntimeException error) {
            fail();
        }
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket source, ByteBuffer data, boolean last) {
        if (closed.get()) {
            return null;
        }
        if (data.remaining() > MAX_BINARY - binary.size()) {
            fail();
            return null;
        }
        try {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            binary.writeBytes(bytes);
            if (last) {
                byte[] complete = binary.toByteArray();
                binary.reset();
                if (pullAudio) {
                    audioPaused.set(true);
                }
                audio.accept(ByteBuffer.wrap(complete));
            }
            if (!last || !pullAudio) {
                source.request(1);
            }
        } catch (RuntimeException error) {
            fail();
        }
        return null;
    }

    void resumeAudio() {
        if (isActive() && audioPaused.compareAndSet(true, false)) {
            socket.request(1);
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket source, int statusCode, String reason) {
        disconnect(statusCode);
        return null;
    }

    @Override
    public void onError(WebSocket source, Throwable error) {
        fail();
    }

    @Override
    public synchronized void sendText(String payload) {
        requireActive();
        writing = writing == null ? socket.sendText(payload, true)
                : writing.thenCompose(connected -> connected.sendText(payload, true));
        watchWrite();
    }

    @Override
    public synchronized void sendBinary(byte[] payload) {
        requireActive();
        if (writing != null && !writing.isDone()) {
            throw new IllegalStateException("Speech connection is still writing");
        }
        writing = socket.sendBinary(ByteBuffer.wrap(payload), true);
        watchWrite();
    }

    @Override
    public void sendPing() {
        requireActive();
        socket.sendPing(ByteBuffer.allocate(0));
    }

    private void requireActive() {
        if (!isActive()) {
            throw new IllegalStateException("Speech connection is closed");
        }
    }

    private void watchWrite() {
        writing.whenComplete((connected, error) -> {
            if (error != null) {
                fail();
            }
        });
    }

    private void fail() {
        disconnect(ABNORMAL_CLOSURE);
    }

    private void disconnect(int code) {
        if (closeSocket()) {
            disconnected.accept(code, "");
        }
    }

    @Override
    public void close() {
        closeSocket();
    }

    private boolean closeSocket() {
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        var pending = handshake;
        if (pending != null) {
            pending.cancel(true);
        }
        WebSocket connected = socket;
        if (connected != null) {
            connected.abort();
        }
        return true;
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public String getChannelId() {
        return id;
    }

    @Override
    public boolean isActive() {
        WebSocket connected = socket;
        return connected != null && !closed.get() && !connected.isOutputClosed();
    }

    @Override
    public long getConnectingLatency() {
        return connectionMillis;
    }

    @Override
    public long getHandshakeLatency() {
        return getWsHandshakeLatency();
    }

    @Override
    public long getWsHandshakeLatency() {
        return 0;
    }
}
