package com.remond.speechgateway.media;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;
import org.restcomm.media.core.component.AbstractSink;
import org.restcomm.media.core.component.oob.OOBOutput;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.spi.memory.Frame;

final class MediaCoreDtmfSink extends AbstractSink {

    private static final String DIGITS = "0123456789*#ABCD";

    private final OOBOutput output;
    private volatile Consumer<DtmfPacket> listener = ignored -> { };

    MediaCoreDtmfSink(String name, int componentId, PriorityQueueScheduler scheduler) {
        super(name);
        this.output = new OOBOutput(scheduler, componentId);
        this.output.join(this);
    }

    OOBOutput output() {
        return output;
    }

    void setListener(Consumer<DtmfPacket> listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    @Override
    public void activate() {
        output.start();
    }

    @Override
    public void deactivate() {
        output.stop();
    }

    @Override
    public void onMediaTransfer(Frame frame) throws IOException {
        try {
            if (frame.getLength() != 4) {
                return;
            }
            int from = frame.getOffset();
            byte[] event = frame.getData();
            int tone = event[from] & 0xff;
            boolean end = (event[from + 1] & 0x80) != 0;
            int durationTicks = ((event[from + 2] & 0xff) << 8) | (event[from + 3] & 0xff);
            // DtmfInput 对每个已识别的原始事件恰好生成一个 duration=0 起始帧。
            // 不使用 wall-clock 去重，快速连续同键也会分别上报。
            if (tone <= 15 && !end && durationTicks == 0) {
                // DtmfInput 会合成固定时长帧，无法还原原始 E-bit duration；0 表示未知。
                listener.accept(new DtmfPacket(String.valueOf(DIGITS.charAt(tone)), 0));
            }
        } finally {
            // RestComm 自带旧 sink 没有回收；Gateway 必须保证每帧只回收一次。
            frame.recycle();
        }
    }
}
