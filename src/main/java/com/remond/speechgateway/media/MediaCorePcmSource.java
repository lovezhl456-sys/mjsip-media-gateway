package com.remond.speechgateway.media;

import java.util.ArrayDeque;
import com.remond.speechgateway.media.engine.AudioContext;
import com.remond.speechgateway.media.engine.AudioOrigin;
import org.restcomm.media.core.component.audio.AudioInput;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.Task;
import org.restcomm.media.core.spi.format.AudioFormat;
import org.restcomm.media.core.spi.format.FormatFactory;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;

final class MediaCorePcmSource {

    static final int FRAME_BYTES = 320;
    static final long FRAME_DURATION_NS = 20_000_000L;
    static final int MODEL_QUEUE_FRAMES = 1500;
    static final long INITIAL_GENERATION = 1;
    private static final AudioFormat FORMAT = FormatFactory.createAudioFormat("LINEAR", 8000, 16, 1);
    private static final long IDLE_KEEPALIVE_INTERVAL_NS = 250_000_000L;
    private static final int SIP_STARTUP_SILENCE_FRAMES = 2;
    private static final byte[] SILENCE = new byte[FRAME_BYTES];

    private final PriorityQueueScheduler scheduler;
    private final PlaybackInput input;
    private final int componentId;
    private final int capacity;
    private final Runnable recordDrop;
    private final ArrayDeque<QueuedFrame> frames = new ArrayDeque<>();
    private final ArrayDeque<QueuedFrame> modelFrames = new ArrayDeque<>();
    private long generation = INITIAL_GENERATION;
    private long nextOrder;
    private PlaybackTask playback;
    private boolean scheduled;
    private boolean idleKeepalive;
    private boolean continuousSilence;
    private long nextKeepaliveNs;
    private int startupSilenceFrames;

    MediaCorePcmSource(int componentId, int queueFrames, PriorityQueueScheduler scheduler,
            Runnable recordDrop) {
        this.componentId = componentId;
        this.scheduler = scheduler;
        this.input = new PlaybackInput(componentId);
        this.capacity = queueFrames;
        this.recordDrop = recordDrop;
    }

    int promptWindowFrames() {
        return Math.min(6, capacity);
    }

    AudioInput input() {
        return input;
    }

    synchronized boolean offer(long frameGeneration, byte[] pcm) {
        return offer(frameGeneration, pcm, null);
    }

    synchronized boolean offer(long frameGeneration, byte[] pcm, Runnable transmitted) {
        return offerAligned(frameGeneration,pcm,null,transmitted,false);
    }

    synchronized boolean offerAligned(long frameGeneration,byte[] pcm,byte[] wide,Runnable transmitted,boolean model) {
        if (!accepts(frameGeneration, pcm) || (wide!=null && wide.length!=640)) {
            return false;
        }
        if (model) {
            if (modelFrames.size() == MODEL_QUEUE_FRAMES) return false;
            enqueue(modelFrames, pcm, wide, new ModelAudioReceipt(transmitted));
            return true;
        }
        if (frames.size() == capacity) {
            frames.removeFirst().frame().recycle();
            recordDrop.run();
        }
        enqueue(frames, pcm, wide, transmitted);
        return true;
    }

    synchronized boolean offerModelAudio(long frameGeneration, byte[] pcm, Runnable transmitted) {
        return offerAligned(frameGeneration,pcm,null,transmitted,true);
    }

    synchronized boolean hasQueuedModelAudio(long frameGeneration) {
        return generation == frameGeneration && !modelFrames.isEmpty();
    }

    private boolean accepts(long frameGeneration, byte[] pcm) {
        return playback != null && frameGeneration == generation && pcm != null && pcm.length == FRAME_BYTES;
    }

    private void enqueue(ArrayDeque<QueuedFrame> queue, byte[] pcm, byte[] wide, Runnable transmitted) {
        if (FrameTimeline.ACTIVE) {
            long order = nextOrder;
            boolean model = queue == modelFrames;
            FrameTimeline.mark(model ? FrameTimeline.Step.MODEL : FrameTimeline.Step.QUEUE,
                    componentId, order, queue.size());
            Runnable original = transmitted;
            Runnable trace = () -> {
                FrameTimeline.mark(FrameTimeline.Step.RECEIPT, componentId, order, model ? 1 : 0);
                if (original != null) original.run();
            };
            // 保留模型收据的类型，不能因开启测量改变待播判断。
            transmitted = model ? new ModelAudioReceipt(trace) : trace;
        }
        var frame=pcmFrame(pcm,transmitted);
        if (wide!=null) frame.setAudioContext(new AudioContext(AudioOrigin.ORIGINAL,wide));
        queue.addLast(new QueuedFrame(nextOrder++,frame));
        scheduleIfNeeded();
    }

    private Frame pcmFrame(byte[] pcm, Runnable transmitted) {
        Frame frame = Memory.allocate(FRAME_BYTES);
        System.arraycopy(pcm, 0, frame.getData(), 0, FRAME_BYTES);
        frame.setOffset(0);
        frame.setLength(FRAME_BYTES);
        frame.setDuration(FRAME_DURATION_NS);
        frame.setFormat(FORMAT);
        frame.setTransmitCallback(transmitted);
        frame.setPlaybackGeneration(generation);
        return frame;
    }

    synchronized void advanceGeneration(long nextGeneration) {
        if (playback != null) {
            generation = nextGeneration;
            clear();
        }
    }

    synchronized void activate() {
        if (playback == null) {
            input.activate();
            playback = new PlaybackTask();
        }
    }

    void enableIdleKeepalive() {
        enableIdleKeepalive(false);
    }

    synchronized void enableIdleKeepalive(boolean continuous) {
        if (playback != null && !idleKeepalive) {
            idleKeepalive = true;
            continuousSilence = continuous;
            startupSilenceFrames = continuous ? 0 : SIP_STARTUP_SILENCE_FRAMES;
            scheduleIfNeeded();
        }
    }

    synchronized void deactivate() {
        if (playback != null) {
            playback.cancel();
            playback = null;
            scheduled = false;
            idleKeepalive = false;
            continuousSilence = false;
            startupSilenceFrames = 0;
            input.deactivate();
            clear();
        }
    }

    private void clear() {
        while (!frames.isEmpty()) {
            frames.removeFirst().frame().recycle();
        }
        while (!modelFrames.isEmpty()) {
            modelFrames.removeFirst().frame().recycle();
        }
        // The mixer may poll concurrently. Drain by polling until empty instead of checking size first.
        Frame frame;
        while ((frame = input.poll()) != null) {
            frame.recycle();
        }
    }

    private void scheduleIfNeeded() {
        // Enqueue, idle detection and mixer handoff share one lock. An offer cannot miss a wakeup.
        if (!scheduled && (idleKeepalive || !frames.isEmpty() || !modelFrames.isEmpty())) {
            scheduler.submit(playback, PriorityQueueScheduler.INPUT_QUEUE);
            scheduled = true;
        }
    }

    private Frame pollNext() {
        QueuedFrame first = frames.peekFirst();
        QueuedFrame model = modelFrames.peekFirst();
        if (model != null && (first == null || model.order() < first.order())) {
            if (FrameTimeline.ACTIVE) FrameTimeline.mark(FrameTimeline.Step.PICK, componentId, model.order(), scheduler.getMediaCycle());
            return modelFrames.removeFirst().frame();
        }
        if (FrameTimeline.ACTIVE && first != null)
            FrameTimeline.mark(FrameTimeline.Step.PICK, componentId, first.order(), scheduler.getMediaCycle());
        return first == null ? null : frames.removeFirst().frame();
    }

    private Frame nextPlaybackFrame() {
        boolean queued = !frames.isEmpty() || !modelFrames.isEmpty();
        // WebRTC 接收端需要连续的时钟。静音仅在空闲的当拍生成，不排队、不抢占首个有声帧。
        if (continuousSilence) return queued ? pollNext() : pcmFrame(SILENCE, null);
        long now = idleKeepalive ? scheduler.getClock().getTime() : 0;
        if (startupSilenceFrames > 0) {
            // Prime the bridged RTP leg while keeping any admitted speech in its original order.
            startupSilenceFrames--;
            nextKeepaliveNs = now + IDLE_KEEPALIVE_INTERVAL_NS;
            return pcmFrame(SILENCE, null);
        }
        if (!queued && (!idleKeepalive || now - nextKeepaliveNs < 0)) {
            return null;
        }
        if (idleKeepalive) {
            nextKeepaliveNs = now + IDLE_KEEPALIVE_INTERVAL_NS;
        }
        // A transparent RTP bridge can block waiting for a packet even after the other leg hangs up.
        return queued ? pollNext() : pcmFrame(SILENCE, null);
    }

    private record QueuedFrame(long order, Frame frame) {}

    record ModelAudioReceipt(Runnable transmitted) implements Runnable {
        @Override
        public void run() {
            if (transmitted != null) {
                transmitted.run();
            }
        }
    }

    private final class PlaybackTask extends Task {
        @Override
        public int getQueueNumber() {
            return PriorityQueueScheduler.INPUT_QUEUE;
        }

        @Override
        public long perform() {
            synchronized (MediaCorePcmSource.this) {
                if (playback == this) {
                    scheduled = false;
                    try {
                        input.perform(nextPlaybackFrame());
                    } finally {
                        scheduleIfNeeded();
                    }
                }
            }
            return 0;
        }
    }

    private static final class PlaybackInput extends AudioInput {
        private PlaybackInput(int componentId) {
            super(componentId, FRAME_BYTES);
        }

        @Override
        public void activate() {
            start();
        }

        @Override
        public void deactivate() {
            stop();
        }
    }
}
