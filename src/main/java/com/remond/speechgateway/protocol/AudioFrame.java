package com.remond.speechgateway.protocol;

import java.util.Arrays;
import java.util.Objects;

/**
 * Gateway 与 Agent 之间的单声道 PCM S16LE 音频块。
 *
 * <p>{@code generation} 和 {@code sequence} 使用 long 承载协议中的无符号
 * 32 位整数。{@code timestampNs} 按 64 位原始位模式保存。</p>
 */
public record AudioFrame(
        int type,
        long generation,
        long sequence,
        long timestampNs,
        int sampleRate,
        byte[] payload) {

    public static final int TYPE_INPUT_AUDIO = 1;
    public static final int TYPE_OUTPUT_AUDIO = 2;
    public static final int SAMPLE_RATE_8_KHZ = 8_000;
    public static final int SAMPLE_RATE_16_KHZ = 16_000;
    public static final int BYTES_PER_SAMPLE = 2;
    public static final int MAX_AUDIO_SECONDS = 2;
    public static final long MAX_UNSIGNED_INT = 0xffff_ffffL;

    public AudioFrame {
        if (type != TYPE_INPUT_AUDIO && type != TYPE_OUTPUT_AUDIO) {
            throw new IllegalArgumentException("unsupported audio frame type: " + type);
        }
        requireUnsignedInt("generation", generation);
        requireUnsignedInt("sequence", sequence);
        if (sampleRate != SAMPLE_RATE_8_KHZ && sampleRate != SAMPLE_RATE_16_KHZ) {
            throw new IllegalArgumentException("unsupported audio sample rate: " + sampleRate);
        }

        payload = Objects.requireNonNull(payload, "payload").clone();
        if ((payload.length & 1) != 0) {
            throw new IllegalArgumentException("PCM S16LE payload must contain complete 16-bit samples");
        }
        int maximumPayloadLength = sampleRate * BYTES_PER_SAMPLE * MAX_AUDIO_SECONDS;
        if (payload.length > maximumPayloadLength) {
            throw new IllegalArgumentException(
                    "audio payload exceeds the 2-second limit for " + sampleRate + " Hz audio");
        }
    }

    /**
     * 返回副本，避免 WebSocket 读缓冲区复用或上层修改破坏已校验的帧。
     */
    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object candidate) {
        if (this == candidate) {
            return true;
        }
        if (!(candidate instanceof AudioFrame other)) {
            return false;
        }
        return type == other.type
                && generation == other.generation
                && sequence == other.sequence
                && timestampNs == other.timestampNs
                && sampleRate == other.sampleRate
                && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(type, generation, sequence, timestampNs, sampleRate);
        return 31 * result + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "AudioFrame[type=" + type
                + ", generation=" + generation
                + ", sequence=" + sequence
                + ", timestampNs=" + timestampNs
                + ", sampleRate=" + sampleRate
                + ", payloadLength=" + payload.length
                + ']';
    }

    private static void requireUnsignedInt(String field, long value) {
        if (value < 0 || value > MAX_UNSIGNED_INT) {
            throw new IllegalArgumentException(field + " must be an unsigned 32-bit integer: " + value);
        }
    }
}
