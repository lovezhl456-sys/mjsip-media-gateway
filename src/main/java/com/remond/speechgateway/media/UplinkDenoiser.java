package com.remond.speechgateway.media;

import com.remond.voice.trace.VoiceTrace;

/** One ordered telephone stream. Synchronization only protects this stream's native handle. */
public final class UplinkDenoiser {
    private static final int BUCKET_US = 25;
    private final boolean enabled;
    private final long[] durations;
    private long handle;
    private Long lastCut;
    private long lastCaptureNs;
    private long lastCycle = PcmPacket.UNKNOWN_MEDIA_CYCLE;
    private final byte[] gapFrame;
    private long processed;
    private long raw;
    private long fallback;
    private long maxUs;
    private String failure;
    private boolean closed;

    public UplinkDenoiser(boolean enabled) {
        this.enabled = enabled;
        gapFrame = enabled ? new byte[320] : null;
        durations = enabled ? new long[1025] : null;
    }

    private static final class Library {
        static final boolean AVAILABLE = load();

        private static boolean load() {
            String path = System.getenv("MJSIP_DENOISE_LIBRARY");
            if (path == null || path.isBlank()) return false;
            try {
                System.load(path);
                return true;
            } catch (LinkageError | SecurityException e) {
                return false;
            }
        }
    }

    public synchronized PcmPacket apply(PcmPacket packet, boolean answered, Long inputCut) {
        if (closed) return packet;
        if (!enabled || !answered) {
            raw++;
            return packet;
        }
        long start = System.nanoTime();
        if (failure == null) {
            byte[] pcm = packet.pcm16le(); // private copy; raw recording and fallback keep the input
            try {
                if (pcm.length != 320 || packet.sampleRate() != 8000) failure = "invalid_frame";
                else if (!Library.AVAILABLE) failure = "library";
                else if (prepareStream(packet, inputCut)) {
                    if (!process(handle, pcm)) {
                        failure = "process";
                    } else {
                        long us = (System.nanoTime() - start + 999) / 1000;
                        int bucket = (int) Math.min(durations.length - 1, (us + BUCKET_US - 1) / BUCKET_US);
                        durations[bucket]++;
                        maxUs = Math.max(maxUs, us);
                        processed++;
                        return new PcmPacket(pcm, 8000, packet.timestampNs(), packet.mediaCycle());
                    }
                }
            } catch (LinkageError e) {
                failure = "library";
            }
        }
        raw++;
        fallback++;
        return packet;
    }

    // Each media cycle represents 20 ms. Advance short gaps with discarded silence.
    // Longer gaps and external input cuts start a fresh stream on the current speech frame.
    private boolean prepareStream(PcmPacket packet, Long cut) {
        long cycle = packet.mediaCycle();
        long elapsed = packet.timestampNs() - lastCaptureNs;
        lastCaptureNs = packet.timestampNs();
        long delta = cycle >= 0 && lastCycle >= 0 ? cycle - lastCycle : 1;
        if (handle != 0 && (!java.util.Objects.equals(lastCut, cut) || delta < 0 || delta > 3
                || elapsed < 0 || elapsed >= 80_000_000L)) {
            destroy(handle);
            handle = 0;
        }
        lastCycle = cycle;
        lastCut = cut;
        if (handle == 0) {
            handle = create();
            if (handle == 0) failure = "init";
        } else {
            for (long i = 1; i < delta; i++) {
                java.util.Arrays.fill(gapFrame, (byte) 0);
                if (!process(handle, gapFrame)) {
                    failure = "process";
                    break;
                }
            }
        }
        return failure == null;
    }

    public synchronized void close(VoiceTrace.Call timing) {
        if (closed) return;
        closed = true;
        if (handle != 0) {
            destroy(handle);
            handle = 0;
        }
        timing.denoiseSummary(enabled, processed, raw, fallback, percentile95(), failure);
    }

    private long percentile95() {
        if (processed == 0) return 0;
        long remaining = processed - processed / 20;
        for (int i = 0; i < durations.length - 1; i++) {
            remaining -= durations[i];
            if (remaining <= 0) return i * BUCKET_US;
        }
        return maxUs;
    }

    private static native long create();
    private static native boolean process(long handle, byte[] pcm);
    private static native void destroy(long handle);
}
