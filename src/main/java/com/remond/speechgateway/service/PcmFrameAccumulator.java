package com.remond.speechgateway.service;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class PcmFrameAccumulator {

    private final int frameBytes;
    private final int maximumBytes;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    PcmFrameAccumulator(int frameBytes, int maximumBytes) {
        this.frameBytes = frameBytes;
        this.maximumBytes = maximumBytes;
    }

    synchronized List<byte[]> append(byte[] data) {
        if (data == null || data.length == 0) {
            return List.of();
        }
        // A valid message may continue the partial frame left by the previous message.
        if (data.length > maximumBytes) {
            throw new IllegalArgumentException("下行 PCM 超过会话缓冲上限");
        }
        pending.writeBytes(data);
        byte[] all = pending.toByteArray();
        int complete = all.length / frameBytes;
        if (complete == 0) {
            return List.of();
        }

        List<byte[]> frames = new ArrayList<>(complete);
        for (int index = 0; index < complete; index++) {
            int offset = index * frameBytes;
            frames.add(Arrays.copyOfRange(all, offset, offset + frameBytes));
        }
        pending.reset();
        pending.writeBytes(Arrays.copyOfRange(all, complete * frameBytes, all.length));
        return frames;
    }

    synchronized void clear() {
        pending.reset();
    }
}
