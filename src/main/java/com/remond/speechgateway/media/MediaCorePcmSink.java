package com.remond.speechgateway.media;

import com.remond.speechgateway.media.engine.AudioContext;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;
import org.restcomm.media.core.component.AbstractSink;
import org.restcomm.media.core.component.audio.AudioOutput;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.spi.memory.Frame;

final class MediaCorePcmSink extends AbstractSink {

    private final AudioOutput output;
    private final PriorityQueueScheduler scheduler;
    private volatile Consumer<PcmPacket> listener = ignored -> { };

    MediaCorePcmSink(String name, int componentId, PriorityQueueScheduler scheduler) {
        super(name);
        this.scheduler = scheduler;
        this.output = new AudioOutput(scheduler, componentId);
        this.output.join(this);
    }

    AudioOutput output() {
        return output;
    }

    void setListener(Consumer<PcmPacket> listener) {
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
        long capturedAt = System.nanoTime();
        try {
            int from = frame.getOffset();
            byte[] copy = Arrays.copyOfRange(frame.getData(), from, from + frame.getLength());
            listener.accept(new PcmPacket(copy, 8000, capturedAt, scheduler.getMediaCycle(),
                    frame.getAudioContext() instanceof AudioContext audio ? audio : null));
        } finally {
            frame.recycle();
        }
    }
}
