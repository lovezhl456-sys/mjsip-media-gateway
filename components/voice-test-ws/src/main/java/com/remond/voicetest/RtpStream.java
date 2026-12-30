package com.remond.voicetest;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;

/** v1 固定 20 ms G.711，不接收扩展、CSRC、填充和未经协商的 RTCP。两向各自持有实例。 */
public final class RtpStream {
    public static final int SAMPLES = 160;
    public static final int HEADER = 12;
    public static final int SIZE = HEADER + SAMPLES;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final int type;
    private int sequence, timestamp, ssrc;
    private boolean first = true;
    private long skipped;

    public RtpStream(int type) { this(type, RANDOM.nextInt(), RANDOM.nextInt(), RANDOM.nextInt()); }
    RtpStream(int type, int sequence, int timestamp, int ssrc) {
        if (type != 0 && type != 8) throw new IllegalArgumentException("G.711 only");
        this.type = type;
        this.sequence = sequence & 0xffff;
        this.timestamp = timestamp;
        this.ssrc = ssrc;
    }

    public byte[] packet(byte[] payload, int elapsedFrames) {
        if (payload.length != SAMPLES || elapsedFrames < 1) throw new IllegalArgumentException("audio duration");
        if (!first) timestamp += elapsedFrames * SAMPLES;
        var bytes = ByteBuffer.allocate(SIZE);
        bytes.put((byte) 0x80).put((byte) (type | (first ? 0x80 : 0)));
        bytes.putShort((short) sequence).putInt(timestamp).putInt(ssrc).put(payload);
        first = false;
        sequence = (sequence + 1) & 0xffff;
        return bytes.array();
    }

    /** WS 已保证有序。拒绝旧包和源切换，保留未送出采样的时间缺口。 */
    public byte[] accept(ByteBuffer frame) {
        var b = frame.slice().order(ByteOrder.BIG_ENDIAN);
        if (b.remaining() != SIZE || b.get() != (byte) 0x80 || (b.get() & 0x7f) != type) {
            throw new IllegalArgumentException("RTP format");
        }
        int next = Short.toUnsignedInt(b.getShort()), tick = b.getInt(), source = b.getInt();
        if (!first) {
            int delta = (next - sequence) & 0xffff;
            long ticks = Integer.toUnsignedLong(tick - timestamp);
            if (source != ssrc || delta == 0 || delta >= 0x8000 || ticks < (long) delta * SAMPLES
                    || ticks % SAMPLES != 0 || ticks > 8000 * 60) throw new IllegalArgumentException("RTP clock");
            skipped += ticks / SAMPLES - 1;
        }
        first = false;
        sequence = next;
        timestamp = tick;
        ssrc = source;
        var payload = new byte[SAMPLES];
        b.get(payload);
        return payload;
    }

    public long skipped() { return skipped; }
}
