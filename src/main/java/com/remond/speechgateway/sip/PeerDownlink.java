package com.remond.speechgateway.sip;

import com.remond.speechgateway.media.FrameTimeline;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.restcomm.media.core.codec.g711.ulaw.Decoder;
import org.restcomm.media.core.spi.memory.Memory;

/** 每个接收端单独去重。备用在接手时合并原主接入进度，避免迟到的 UDP 包复播。 */
final class PeerDownlink {
    private final Decoder decoder = new Decoder();
    private int previous = -1;
    private ByteBuffer progress;

    void checkpoint(ByteBuffer target, boolean restoring) throws IOException {
        if (target.capacity() != PeerHandoff.BIDIRECTIONAL_CLOCK) return;
        int value = restoring ? target.getInt(Long.BYTES) : 0;
        if (value < 0 || value > 65536) throw new IOException("Invalid receive clock");
        previous = value - 1;
        progress = target;
        record();
    }

    boolean primed() { return previous >= 0; }

    void merge(PeerDownlink standby) {
        int next = standby.previous;
        if (next >= 0 && (previous < 0 || (short)(next - previous) > 0)) previous = next;
        record();
    }

    private void record() {
        if (progress != null) progress.putInt(Long.BYTES, previous + 1);
    }

    byte[] decode(ByteBuffer receive, int size, int peerPort, boolean local, boolean standby) {
        if (size < 12 || (receive.get(0) & 0xc0) != 0x80 || (receive.get(1) & 127) != 0) return null;
        int offset = 12 + (receive.get(0) & 15) * 4;
        if ((receive.get(0) & 0x10) != 0) {
            if (size < offset + 4) return null;
            offset += 4 + 4 * Short.toUnsignedInt(receive.getShort(offset + 2));
        }
        int padding = (receive.get(0) & 0x20) == 0 ? 0 : receive.get(size - 1) & 255;
        int sequence = Short.toUnsignedInt(receive.getShort(2));
        if (size - offset - padding != 160 || previous >= 0 && (short) (sequence - previous) <= 0) return null;
        previous = sequence;
        // 先登记再交给播放队列，退出后晚到的另一份包不能在接手进程里复播。
        record();
        if (standby) FrameTimeline.standby(peerPort,sequence,receive.getInt(4));
        else FrameTimeline.received(peerPort, sequence, receive.getInt(4), local);
        var payload = Memory.allocate(160);
        try {
            payload.setOffset(0);
            payload.setLength(160);
            receive.position(offset).get(payload.getData(), 0, 160);
            var pcm = decoder.process(payload);
            try { return java.util.Arrays.copyOfRange(pcm.getData(), pcm.getOffset(), pcm.getOffset() + 320); }
            finally { pcm.recycle(); }
        } finally { payload.recycle(); }
    }
}
