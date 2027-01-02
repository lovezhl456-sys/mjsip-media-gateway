package com.remond.speechgateway.media;

import com.remond.speechgateway.media.engine.G711;

import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.concurrent.TimeUnit;

/** 仅媒体输出线程调用。不把临时空档变成后续每轮都要付出的等待。 */
final class IdleUplinkRecovery {
    private static final long FRAME_NS=TimeUnit.MILLISECONDS.toNanos(20);
    private static final long BUFFERED_NS=TimeUnit.MILLISECONDS.toNanos(30);
    private static final int QUIET_FRAMES=100, RECHECK_FRAMES=10;
    private final BooleanSupplier eligible;
    private final IntFunction<byte[]> read;
    private long firstNs, count, recovered;
    private int quiet, late;

    IdleUplinkRecovery(BooleanSupplier eligible,IntFunction<byte[]> read) {
        this.eligible=eligible;
        this.read=read;
    }

    long recovered() { return recovered; }

    PcmPacket next(PcmPacket in) {
        if (!eligible.getAsBoolean()) {
            count=quiet=late=0;
            return null;
        }
        if (count==0) firstNs=in.timestampNs();
        long debt=in.timestampNs()-firstNs-count++*FRAME_NS;
        int type=in.idlePayload();
        if (type<0) { quiet=late=0; return null; }
        if (quiet<QUIET_FRAMES) quiet++;
        if (debt<BUFFERED_NS) { late=0; return null; }
        // 先观察连续两秒的原始数字静音。持续十拍落后才试读一包，避免误判短时忙碌。
        if (++late<RECHECK_FRAMES || quiet<QUIET_FRAMES) return null;
        late=0;
        byte[] payload=read.apply(type);
        if (payload==null) return null;
        count++;
        recovered++;
        return new PcmPacket(G711.decode(payload,type),8000,System.nanoTime(),in.mediaCycle());
    }
}
