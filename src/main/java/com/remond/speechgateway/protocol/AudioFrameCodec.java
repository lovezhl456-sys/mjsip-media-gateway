package com.remond.speechgateway.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/** 编解码 v1 WebSocket 音频消息的 28 字节大端头部。 */
public final class AudioFrameCodec {

    public static final int HEADER_SIZE = 28;
    public static final int VERSION = 1;
    public static final int ENCODING_PCM_S16LE = 1;
    public static final int FLAGS_NONE = 0;

    private AudioFrameCodec() {
    }

    public static byte[] encode(AudioFrame frame) {
        Objects.requireNonNull(frame, "frame");
        byte[] payload = frame.payload();
        ByteBuffer encoded = ByteBuffer.allocate(HEADER_SIZE + payload.length).order(ByteOrder.BIG_ENDIAN);
        encoded.put((byte) VERSION);
        encoded.put((byte) frame.type());
        encoded.put((byte) ENCODING_PCM_S16LE);
        encoded.put((byte) FLAGS_NONE);
        encoded.putInt((int) frame.generation());
        encoded.putInt((int) frame.sequence());
        encoded.putLong(frame.timestampNs());
        encoded.putInt(frame.sampleRate());
        encoded.putInt(payload.length);
        encoded.put(payload);
        return encoded.array();
    }

    public static AudioFrame decode(byte[] message) {
        Objects.requireNonNull(message, "message");
        if (message.length < HEADER_SIZE) {
            throw new IllegalArgumentException(
                    "audio frame is shorter than the " + HEADER_SIZE + "-byte header");
        }

        ByteBuffer encoded = ByteBuffer.wrap(message).order(ByteOrder.BIG_ENDIAN);
        int version = Byte.toUnsignedInt(encoded.get());
        int type = Byte.toUnsignedInt(encoded.get());
        int encoding = Byte.toUnsignedInt(encoded.get());
        int flags = Byte.toUnsignedInt(encoded.get());
        long generation = Integer.toUnsignedLong(encoded.getInt());
        long sequence = Integer.toUnsignedLong(encoded.getInt());
        long timestampNs = encoded.getLong();
        int sampleRate = encoded.getInt();
        long declaredPayloadLength = Integer.toUnsignedLong(encoded.getInt());
        int actualPayloadLength = message.length - HEADER_SIZE;

        if (version != VERSION) {
            throw new IllegalArgumentException("unsupported audio frame version: " + version);
        }
        if (encoding != ENCODING_PCM_S16LE) {
            throw new IllegalArgumentException("unsupported audio encoding: " + encoding);
        }
        if (flags != FLAGS_NONE) {
            throw new IllegalArgumentException("unsupported audio flags: " + flags);
        }
        if (declaredPayloadLength != actualPayloadLength) {
            throw new IllegalArgumentException(
                    "audio payload length is " + actualPayloadLength
                            + ", header declares " + declaredPayloadLength);
        }
        if (type != AudioFrame.TYPE_INPUT_AUDIO && type != AudioFrame.TYPE_OUTPUT_AUDIO) {
            throw new IllegalArgumentException("unsupported audio frame type: " + type);
        }
        if (sampleRate != AudioFrame.SAMPLE_RATE_8_KHZ
                && sampleRate != AudioFrame.SAMPLE_RATE_16_KHZ) {
            throw new IllegalArgumentException("unsupported audio sample rate: " + sampleRate);
        }
        if ((actualPayloadLength & 1) != 0) {
            throw new IllegalArgumentException("PCM S16LE payload must contain complete 16-bit samples");
        }
        int maximumPayloadLength = sampleRate
                * AudioFrame.BYTES_PER_SAMPLE
                * AudioFrame.MAX_AUDIO_SECONDS;
        if (actualPayloadLength > maximumPayloadLength) {
            throw new IllegalArgumentException(
                    "audio payload exceeds the 2-second limit for " + sampleRate + " Hz audio");
        }

        byte[] payload = new byte[actualPayloadLength];
        encoded.get(payload);
        return new AudioFrame(type, generation, sequence, timestampNs, sampleRate, payload);
    }
}
