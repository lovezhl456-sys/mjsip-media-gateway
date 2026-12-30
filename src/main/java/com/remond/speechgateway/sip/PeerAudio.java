package com.remond.speechgateway.sip;

import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.media.FrameTimeline;
import com.remond.speechgateway.media.local.LocalDownlink;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.restcomm.media.core.codec.g711.ulaw.Encoder;
import org.restcomm.media.core.spi.memory.Memory;

/** 同机引擎的单声道 PCMU 媒体腿。网络和编解码仅在本通工作线程进行，收发队列按通话隔离。 */
final class PeerAudio implements AutoCloseable {
    private record Input(long generation, byte[] pcm) {}
    // 仅忽略连接完成前、首个非零采样前的纯静音。轻声、欢迎语及其句间停顿都须保留。
    static final class Greeting {
        private final ArrayDeque<byte[]> frames = new ArrayDeque<>();
        void hold(byte[] pcm) throws IOException {
            if (frames.isEmpty() && silent(pcm)) return;
            if (frames.size() >= 150) throw new IOException("Peer startup backlog");
            frames.addLast(pcm);
        }
        private static boolean silent(byte[] pcm) {
            for (byte sample : pcm) if (sample != 0) return false;
            return true;
        }
        byte[] take() { return frames.removeFirst(); }
        boolean pending() { return !frames.isEmpty(); }
        void clear() { frames.clear(); }
    }

    // 浏览器在停顿、静音和保持期间可能完全停发。9989 的句末判定仍需要输入时钟。
    // 容忍两个缺帧，之后按 20 ms 补纯静音。调度停顿后从当前时刻继续，不突发补发。
    static final class InputClock {
        private static final long FRAME = TimeUnit.MILLISECONDS.toNanos(20);
        private long due;

        InputClock(long now) { received(now); }
        void received(long now) { due = now + 3 * FRAME; }

        long waitMillis(long now) {
            // select(0) 表示无限等待，过期时必须立即处理。
            return due <= now ? 0 : 1 + TimeUnit.NANOSECONDS.toMillis(due - now - 1);
        }

        boolean needsSilence(long now) {
            if (now - due < 0) return false;
            due = (now - due >= FRAME ? now : due) + FRAME;
            return true;
        }
    }

    private static final byte[] SILENCE = new byte[320];
    private InputClock inputClock;
    private final ArrayBlockingQueue<Input> incoming = new ArrayBlockingQueue<>(12);
    private final ArrayBlockingQueue<Integer> digits = new ArrayBlockingQueue<>(16);
    private final DatagramChannel channel;
    private final DatagramChannel reports;
    private final Encoder encoder = new Encoder();
    private final PeerDownlink downlink = new PeerDownlink();
    private LocalDownlink.Receiver inherited;
    private final ByteBuffer send = ByteBuffer.allocate(172);
    private final ByteBuffer receive = ByteBuffer.allocate(2048);
    private final SpeechBackend.Output out;
    private final AtomicLong generation;
    private final Thread pump;
    private final int ssrc;
    private final boolean restoring;
    private ByteBuffer progress;
    private int timestamp = ThreadLocalRandom.current().nextInt();
    private int seq = ThreadLocalRandom.current().nextInt(65536);
    private int peerPort;
    private String downlinkId;
    private int tone, toneFrame;
    private volatile boolean events;
    private volatile boolean running;
    private volatile Selector inputReady;

    PeerAudio(SpeechBackend.Output out, AtomicLong generation) throws IOException {
        this(out,generation,null,0);
    }

    PeerAudio(SpeechBackend.Output out, AtomicLong generation, PeerHandoff.Binding saved, int localPort) throws IOException {
        restoring = saved != null;
        ssrc = saved == null ? ThreadLocalRandom.current().nextInt() : saved.ssrc();
        if (saved != null) {
            seq = (int) (saved.next() >>> 32);
            timestamp = (int) saved.next();
        }
        this.out = out;
        this.generation = generation;
        var pair = bindPair(localPort);
        channel = pair[0];
        reports = pair[1];
        pump = new Thread(this::process, "gateway-local-ai-rtp");
        pump.setDaemon(true);
    }

    private static DatagramChannel[] bindPair(int required) throws IOException {
        for (int i = 0; i < 32; i++) {
            DatagramChannel rtp = DatagramChannel.open();
            DatagramChannel rtcp = null;
            boolean bound = false;
            try {
                rtp.bind(new InetSocketAddress("127.0.0.1", required));
                int port = ((InetSocketAddress) rtp.getLocalAddress()).getPort();
                if (port % 2 != 0 || port > 65534) continue;
                rtcp = DatagramChannel.open();
                rtcp.bind(new InetSocketAddress("127.0.0.1", port + 1));
                rtp.configureBlocking(false);
                rtcp.configureBlocking(false);
                bound = true;
                return new DatagramChannel[]{rtp, rtcp};
            } catch (java.net.BindException retry) {
                // 指定端口由持有该通租约的调用方统一处理，不能在此忙等或悄悄换端口。
                if (required != 0) throw retry;
            } finally {
                if (!bound) {
                    rtp.close();
                    if (rtcp != null) rtcp.close();
                }
            }
        }
        throw new IOException("No local peer RTP pair");
    }

    int port() throws IOException { return ((InetSocketAddress) channel.getLocalAddress()).getPort(); }
    int ssrc() { return ssrc; }
    void checkpoint(ByteBuffer target) throws IOException {
        downlink.checkpoint(target,restoring);
        progress = target;
        markNext(timestamp);
    }
    private void markNext(int next) {
        if (progress != null) progress.putLong(0, ((long) (seq & 65535) << 32) | Integer.toUnsignedLong(next));
    }

    boolean healthy() { return running; }

    void start(int port, boolean telephoneEvents, boolean continuousInput) throws IOException {
        start(port, telephoneEvents, continuousInput, null);
    }

    void start(int port, boolean telephoneEvents, boolean continuousInput, String id) throws IOException {
        start(port,telephoneEvents,continuousInput,id,null);
    }

    void start(int port, boolean telephoneEvents, boolean continuousInput, String id, StandbyAudio standby)
            throws IOException {
        downlinkId = id;
        channel.connect(new InetSocketAddress("127.0.0.1", port));
        reports.connect(new InetSocketAddress("127.0.0.1", port + 1));
        events = telephoneEvents;
        peerPort = port;
        if (continuousInput) inputClock = new InputClock(System.nanoTime());
        if (standby != null) inherited = standby.transfer(downlink);
        running = true;
        pump.start();
    }

    void offer(long current, byte[] pcm) {
        if (pcm.length != 320 || !running) return;
        var input = new Input(current, pcm);
        if (!incoming.offer(input)) {
            incoming.poll();
            incoming.offer(input);
        }
        Selector ready = inputReady;
        if (ready != null) ready.wakeup();
    }

    void digit(String digit) {
        int index = "0123456789*#ABCD".indexOf(digit);
        if (events && digit.length() == 1 && index >= 0) digits.offer(index);
    }

    private LocalDownlink.Receiver receiver(Selector selector) throws IOException {
        if (inherited != null && inherited.attach(selector)) return inherited;
        return LocalDownlink.listen(downlinkId, peerPort, port(), selector);
    }

    private void process() {
        var initial = new Greeting();
        long current = generation.get();
        boolean started = inherited != null && downlink.primed();
        // 下行在 RTP 可读时直接唤醒，上行入队也唤醒同一线程。空闲时只等待真实的补帧期限。
        try (var ready = Selector.open();
             var local = receiver(ready)) {
            channel.register(ready, SelectionKey.OP_READ);
            reports.register(ready, SelectionKey.OP_READ);
            inputReady = ready;
            while (running) {
                if (incoming.isEmpty()) {
                    long wait = inputClock == null ? 1000 : inputClock.waitMillis(System.nanoTime());
                    if (started && initial.pending()) wait = Math.min(wait, 5);
                    if (wait > 0) ready.select(wait);
                    ready.selectedKeys().clear();
                }
                if (!running || Thread.currentThread().isInterrupted()) break;
                var frame = incoming.poll();
                long observed = generation.get();
                if (observed != current) {
                    current = observed;
                    initial.clear();
                    digits.clear();
                    toneFrame = 0;
                }
                receive.clear();
                reports.read(receive);
                if (frame != null && frame.generation == current) {
                    transmit(frame.pcm);
                    if (inputClock != null) inputClock.received(System.nanoTime());
                    started = true;
                } else if (inputClock != null && inputClock.needsSilence(System.nanoTime())) {
                    // 只给本通下游的接收时钟送零值，坐席声音仍隔离在桥接两端。
                    transmit(SILENCE);
                    started = true;
                }
                // 对端可能在浏览器完成 DTLS 前先播欢迎语，先留存最多三秒，首包后再放行。
                if (started && initial.pending()) out.play(current, initial.take(), 8000);
                // 两个来源共用同一序号检查。优先排空本机流，迟到的 UDP 不重复播放。
                if (local != null) drain(local, current, initial, started);
                drain(null, current, initial, started);
            }
        } catch (IOException stopped) {
            // SIP 线程观察 running 并回收两端。
        } finally {
            if (inherited != null) inherited.close();
            inputReady = null;
            running = false;
        }
    }

    private void drain(LocalDownlink.Receiver local, long current, Greeting initial, boolean started) throws IOException {
        for (int batch = 0; batch < 8; batch++) {
            receive.clear();
            int size = local != null ? local.read(receive) : channel.read(receive);
            if (size <= 0) break;
            receive.flip();
            var pcm = downlink.decode(receive,size,peerPort,local != null,false);
            if (pcm == null) continue;
            if (!started || initial.pending()) initial.hold(pcm);
            else out.play(current, pcm, 8000);
        }
    }

    private void header(int type, int eventTime) {
        send.clear().put((byte) 0x80).put((byte) type).putShort((short) seq++).putInt(eventTime).putInt(ssrc);
    }

    private void transmit(byte[] pcm) throws IOException {
        if (toneFrame == 0) {
            var digit = digits.poll();
            if (digit != null) {
                tone = digit;
                toneFrame = 1;
            }
        }
        boolean digit = toneFrame > 0 && toneFrame <= 10;
        if (digit) {
            // 同一按键共用起始时间戳，末尾重发三次 E 位，接听端按事件身份去重。
            header(toneFrame == 1 ? 229 : 101, timestamp - (toneFrame - 1) * 160);
            send.put((byte) tone).put((byte) (toneFrame >= 8 ? 0x8a : 10))
                    .putShort((short) (Math.min(toneFrame, 8) * 160));
        } else {
            header(0, timestamp);
            var raw = Memory.allocate(320);
            try {
                System.arraycopy(pcm, 0, raw.getData(), 0, 320);
                raw.setOffset(0);
                raw.setLength(320);
                var compressed = encoder.process(raw);
                try { send.put(compressed.getData(), compressed.getOffset(), 160); }
                finally { compressed.recycle(); }
            } finally { raw.recycle(); }
        }
        if (toneFrame > 0 && ++toneFrame > 12) toneFrame = 0;
        // 即使进程恰好在发送时退出，接手方也不会重复使用刚发出的包号。
        markNext(timestamp + 160);
        if (channel.write(send.flip()) > 0 && inputClock != null)
            FrameTimeline.forwarded(peerPort, seq - 1, pcm, pcm == SILENCE, digit);
        timestamp += 160;
    }

    @Override public void close() throws IOException {
        running = false;
        pump.interrupt();
        if (inherited != null) inherited.close();
        try { channel.close(); } finally { reports.close(); }
        try { pump.join(200); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
