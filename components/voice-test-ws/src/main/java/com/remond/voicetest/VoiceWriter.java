package com.remond.voicetest;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.LockSupport;

/** 一个写入者独占 WS。控制消息可以越过未发送的声音，已交给 TCP 的旧帧由接收端清理。 */
public final class VoiceWriter implements AutoCloseable {
    public interface Sink {
        void text(String value) throws IOException;
        void binary(byte[] packet) throws IOException;
    }

    private record Sound(long generation, byte[] payload, Runnable receipt) {}
    private final ArrayDeque<String> signals = new ArrayDeque<>();
    private final ArrayDeque<Sound> audio = new ArrayDeque<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final Sink sink;
    private final Thread writer;
    private final byte[] silence = new byte[RtpStream.SAMPLES];
    private RtpStream outgoing;
    private long generation = 1;
    private boolean stopped, closed, sendingAudio;
    private volatile long sendingSince;
    private volatile boolean failed;
    private volatile long packets;
    private volatile long overruns;

    public VoiceWriter(Sink sink) {
        this.sink = sink;
        writer = Thread.ofVirtual().name("voice-test-writer").start(this::loop);
    }

    public synchronized void start(int payloadType) {
        if (outgoing != null || stopped) return;
        outgoing = new RtpStream(payloadType);
        Arrays.fill(silence, (byte) (payloadType == 0 ? 0xff : 0xd5));
        LockSupport.unpark(writer);
    }

    public synchronized void signal(String text) {
        if (closed) return;
        if (signals.size() >= 16) {
            failed = true;
            return;
        }
        signals.addLast(text);
        LockSupport.unpark(writer);
    }

    /** 调用者交出负载所有权，发送成功后才能回执。播放窗口通常至多三帧在途。 */
    public synchronized boolean offer(long turn, byte[] payload, Runnable receipt) {
        if (stopped || failed || generation != turn || payload.length != RtpStream.SAMPLES) return false;
        if (audio.size() >= 12) {
            failed = true;
            return false;
        }
        audio.addLast(new Sound(turn, payload, receipt));
        return true;
    }

    public synchronized boolean pending(long turn) {
        return generation == turn && (!audio.isEmpty() || sendingAudio);
    }

    public synchronized void advance(long next) {
        if (stopped || next <= generation) return;
        generation = next;
        audio.clear();
        signal("{\"type\":\"clear\",\"generation\":" + next + "}");
    }

    public synchronized void stopAudio() {
        stopped = true;
        audio.clear();
        if (!sendingAudio) drained.complete(null);
        LockSupport.unpark(writer);
    }

    public CompletionStage<Void> callbacksStopped() { return drained.minimalCompletionStage(); }
    public long sent() { return packets; }
    public long overruns() { return overruns; }
    public boolean unhealthy() {
        long start = sendingSince;
        return failed || (start != 0 && System.nanoTime() - start > 750_000_000L);
    }

    private void loop() {
        RtpPacer clock = null;
        try {
            while (true) {
                long now = System.nanoTime();
                String signal;
                Sound sample = null;
                RtpStream stream = null;
                long wait = Long.MAX_VALUE;
                synchronized (this) {
                    if (closed || failed) break;
                    signal = signals.pollFirst();
                    if (signal == null && outgoing != null && !stopped) {
                        if (clock == null) clock = new RtpPacer(now);
                        wait = clock.waitNanos(now);
                        if (wait <= 0) {
                            stream = outgoing;
                            sample = audio.pollFirst();
                            sendingAudio = sample != null;
                        }
                    }
                }
                if (signal == null && stream == null) {
                    LockSupport.parkNanos(this, wait);
                    continue;
                }
                sendingSince = now;
                if (signal != null) {
                    sink.text(signal);
                } else {
                    int skipped = clock.advance(now);
                    overruns += skipped;
                    sink.binary(stream.packet(sample == null ? silence : sample.payload(), skipped + 1));
                    clock.sent(System.nanoTime());
                    packets++;
                    boolean current;
                    synchronized (this) {
                        current = sample != null && !stopped && sample.generation() == generation;
                    }
                    if (current && sample.receipt() != null) sample.receipt().run();
                    synchronized (this) {
                        sendingAudio = false;
                        if (stopped) drained.complete(null);
                    }
                }
                sendingSince = 0;
            }
        } catch (IOException | RuntimeException fault) {
            failed = true;
        } finally {
            synchronized (this) {
                sendingAudio = false;
                stopped = true;
                audio.clear();
                drained.complete(null);
            }
        }
    }

    @Override public synchronized void close() {
        closed = true;
        signals.clear();
        stopAudio();
    }
}
