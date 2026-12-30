package com.remond.speechgateway.provider.openai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Tracks generated audio independently from the contiguous prefix sent to the phone. */
final class RealtimePlayback {
    static final int SAMPLE_RATE = 24_000;
    private static final int FRAME_BYTES = SAMPLE_RATE / 50 * 2;
    private static final int MAX_CANCELLED_RESPONSES = 32;
    private final Map<String, Response> responses = new LinkedHashMap<>();
    private final Map<String, Set<String>> cancelledAwaitingDone = new LinkedHashMap<>();
    private long generation = 1;

    synchronized void started(String responseId) {
        if (!responseId.isEmpty()) {
            responses.values().removeIf(Response::fullyDelivered);
            responses.putIfAbsent(responseId, new Response());
        }
    }

    synchronized Truncation registerAudioItem(String responseId, String itemId) {
        if (itemId.isEmpty()) {
            return null;
        }
        Set<String> truncated = cancelledAwaitingDone.get(responseId);
        if (truncated != null && truncated.add(itemId)) {
            // The response was cancelled before this item's ID reached the gateway.
            return new Truncation(itemId, 0);
        }
        Response response = generating(responseId);
        if (response != null) {
            response.parts.computeIfAbsent(itemId, AudioPart::new);
        }
        return null;
    }

    synchronized List<PcmFrame> append(String responseId, String itemId, byte[] pcm) {
        Response response = generating(responseId);
        if (response == null || pcm.length == 0) {
            return List.of();
        }
        AudioPart part = response.parts.computeIfAbsent(itemId, AudioPart::new);
        if (response.overflowed) {
            part.discardedSamples += pcm.length / 2;
            return List.of();
        }
        List<PcmFrame> output = new ArrayList<>();
        part.append(generation, pcm, output);
        return output;
    }

    /** Returns null if the response no longer needs a completion action. */
    synchronized List<PcmFrame> finished(String responseId, boolean completed) {
        cancelledAwaitingDone.remove(responseId);
        Response response = generating(responseId);
        if (response == null) {
            return null;
        }
        response.finished = true;
        List<PcmFrame> output = new ArrayList<>();
        for (AudioPart part : response.parts.values()) {
            part.finish(generation, completed && !response.overflowed, output);
        }
        if (output.isEmpty() && response.fullyDelivered()) {
            responses.remove(responseId);
        }
        return response.overflowed ? null : output;
    }

    synchronized Overflow overflow(String responseId, long frameGeneration) {
        Response response = responses.get(responseId);
        if (generation != frameGeneration || response == null || response.overflowed) {
            return Overflow.IGNORED;
        }
        response.overflowed = true;
        return response.finished ? Overflow.FINISHED : Overflow.GENERATING;
    }

    synchronized Interruption interrupt(long nextGeneration) {
        List<String> cancelled = new ArrayList<>();
        List<Truncation> truncated = new ArrayList<>();
        for (Map.Entry<String, Response> entry : responses.entrySet()) {
            Response response = entry.getValue();
            if (!response.finished) {
                if (!response.overflowed) {
                    cancelled.add(entry.getKey());
                }
                cancelledAwaitingDone.put(entry.getKey(), new HashSet<>(response.parts.keySet()));
                if (cancelledAwaitingDone.size() > MAX_CANCELLED_RESPONSES) {
                    cancelledAwaitingDone.remove(cancelledAwaitingDone.keySet().iterator().next());
                }
            }
            for (AudioPart part : response.parts.values()) {
                long sent = part.sentSamples.get();
                if (!part.itemId.isEmpty() && (!response.finished || sent < part.generatedSamples())) {
                    truncated.add(new Truncation(part.itemId, sent / (SAMPLE_RATE / 1000)));
                }
            }
        }
        responses.clear();
        generation = nextGeneration;
        return new Interruption(cancelled, truncated);
    }

    synchronized void clear() {
        responses.clear();
        cancelledAwaitingDone.clear();
    }

    private Response generating(String id) {
        Response response = responses.get(id);
        return response == null || response.finished ? null : response;
    }

    record PcmFrame(long generation, byte[] pcm, Runnable transmitted) {}

    record Truncation(String itemId, long audioEndMs) {}

    record Interruption(List<String> cancelled, List<Truncation> truncated) {}

    enum Overflow { IGNORED, GENERATING, FINISHED }

    private static final class Response {
        private final Map<String, AudioPart> parts = new LinkedHashMap<>();
        private boolean finished;
        private boolean overflowed;

        private boolean fullyDelivered() {
            return finished && parts.values().stream().noneMatch(AudioPart::hasUnsent);
        }
    }

    private static final class AudioPart {
        private final String itemId;
        private final AtomicLong sentSamples = new AtomicLong();
        private byte[] pending = new byte[FRAME_BYTES];
        private int pendingBytes;
        private long emittedSamples;
        private long discardedSamples;

        private AudioPart(String itemId) {
            this.itemId = itemId;
        }

        private void append(long generation, byte[] pcm, List<PcmFrame> output) {
            for (int offset = 0; offset < pcm.length;) {
                int copied = Math.min(pcm.length - offset, pending.length - pendingBytes);
                System.arraycopy(pcm, offset, pending, pendingBytes, copied);
                offset += copied;
                pendingBytes += copied;
                if (pendingBytes == pending.length) {
                    output.add(emit(generation, pendingBytes));
                    pending = new byte[FRAME_BYTES];
                    pendingBytes = 0;
                }
            }
        }

        private void finish(long generation, boolean completed, List<PcmFrame> output) {
            int completeBytes = pendingBytes & ~1;
            if (completed && completeBytes > 0) {
                Arrays.fill(pending, completeBytes, pending.length, (byte) 0);
                output.add(emit(generation, completeBytes));
            } else {
                discardedSamples += completeBytes / 2;
            }
            pending = null;
            pendingBytes = 0;
        }

        private PcmFrame emit(long generation, int audioBytes) {
            long start = emittedSamples;
            long end = start + audioBytes / 2;
            emittedSamples = end;
            // If a frame was dropped, a later receipt must not hide the gap in the audible prefix.
            Runnable transmitted = itemId.isEmpty() ? null : () -> sentSamples.compareAndSet(start, end);
            return new PcmFrame(generation, pending, transmitted);
        }

        private boolean hasUnsent() {
            return !itemId.isEmpty() && sentSamples.get() < generatedSamples();
        }

        private long generatedSamples() {
            return emittedSamples + pendingBytes / 2 + discardedSamples;
        }
    }
}
