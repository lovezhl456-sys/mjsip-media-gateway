package com.remond.speechgateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class AudioFrameCodecTest {

    @Test
    void encodesExactBigEndianHeaderAndRoundTripsUnsignedFields() {
        byte[] pcm = {0x01, 0x02, (byte) 0xfe, (byte) 0xff};
        AudioFrame frame = new AudioFrame(
                AudioFrame.TYPE_INPUT_AUDIO,
                0xffff_ffffL,
                0x8000_0000L,
                -1L,
                AudioFrame.SAMPLE_RATE_16_KHZ,
                pcm);

        byte[] encoded = AudioFrameCodec.encode(frame);

        assertThat(encoded).hasSize(AudioFrameCodec.HEADER_SIZE + pcm.length);
        assertThat(Arrays.copyOfRange(encoded, 0, 4))
                .containsExactly((byte) 1, (byte) 1, (byte) 1, (byte) 0);
        ByteBuffer header = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN);
        assertThat(Integer.toUnsignedLong(header.getInt(4))).isEqualTo(0xffff_ffffL);
        assertThat(Integer.toUnsignedLong(header.getInt(8))).isEqualTo(0x8000_0000L);
        assertThat(header.getLong(12)).isEqualTo(-1L);
        assertThat(header.getInt(20)).isEqualTo(16_000);
        assertThat(header.getInt(24)).isEqualTo(pcm.length);
        assertThat(AudioFrameCodec.decode(encoded)).isEqualTo(frame);
    }

    @Test
    void protectsPayloadAtConstructionAccessEncodingAndDecodingBoundaries() {
        byte[] source = {1, 2, 3, 4};
        AudioFrame frame = new AudioFrame(2, 7, 42, 1_725_000_000_123_456_789L, 8_000, source);
        source[0] = 99;
        assertThat(frame.payload()).containsExactly((byte) 1, (byte) 2, (byte) 3, (byte) 4);

        byte[] exposed = frame.payload();
        exposed[0] = 88;
        assertThat(frame.payload()).containsExactly((byte) 1, (byte) 2, (byte) 3, (byte) 4);

        byte[] encoded = AudioFrameCodec.encode(frame);
        AudioFrame decoded = AudioFrameCodec.decode(encoded);
        encoded[AudioFrameCodec.HEADER_SIZE] = 77;
        assertThat(decoded.payload()).containsExactly((byte) 1, (byte) 2, (byte) 3, (byte) 4);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedMessages")
    void rejectsMalformedMessages(String ignoredName, byte[] message) {
        assertThatIllegalArgumentException().isThrownBy(() -> AudioFrameCodec.decode(message));
    }

    @Test
    void rejectsInvalidFrameFields() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(0, 0, 0, 0, 8_000, new byte[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, -1, 0, 0, 8_000, new byte[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0x1_0000_0000L, 0, 0, 8_000, new byte[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0, -1, 0, 8_000, new byte[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0, 0, 0, 48_000, new byte[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0, 0, 0, 8_000, new byte[1]));
        assertThatNullPointerException()
                .isThrownBy(() -> new AudioFrame(1, 0, 0, 0, 8_000, null));
    }

    @Test
    void enforcesTwoSecondLimitAtEachSupportedSampleRate() {
        new AudioFrame(1, 0, 0, 0, 8_000, new byte[32_000]);
        new AudioFrame(1, 0, 0, 0, 16_000, new byte[64_000]);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0, 0, 0, 8_000, new byte[32_002]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AudioFrame(1, 0, 0, 0, 16_000, new byte[64_002]));
    }

    private static Stream<Arguments> malformedMessages() {
        byte[] valid = AudioFrameCodec.encode(new AudioFrame(2, 1, 2, 3, 8_000, new byte[] {0, 0}));
        return Stream.of(
                Arguments.of("short header", Arrays.copyOf(valid, 27)),
                Arguments.of("unknown version", withByte(valid, 0, 2)),
                Arguments.of("unknown type", withByte(valid, 1, 9)),
                Arguments.of("unknown encoding", withByte(valid, 2, 2)),
                Arguments.of("nonzero flags", withByte(valid, 3, 1)),
                Arguments.of("unsupported sample rate", withInt(valid, 20, 48_000)),
                Arguments.of("declared length too large", withInt(valid, 24, 4)),
                Arguments.of("declared unsigned length", withInt(valid, 24, -1)),
                Arguments.of("partial PCM sample", withInt(Arrays.copyOf(valid, valid.length - 1), 24, 1)),
                Arguments.of("more than two seconds", oversizedMessage()));
    }

    private static byte[] withByte(byte[] source, int offset, int value) {
        byte[] changed = source.clone();
        changed[offset] = (byte) value;
        return changed;
    }

    private static byte[] withInt(byte[] source, int offset, int value) {
        byte[] changed = source.clone();
        ByteBuffer.wrap(changed).order(ByteOrder.BIG_ENDIAN).putInt(offset, value);
        return changed;
    }

    private static byte[] oversizedMessage() {
        byte[] oversized = new byte[AudioFrameCodec.HEADER_SIZE + 32_002];
        oversized[0] = 1;
        oversized[1] = 1;
        oversized[2] = 1;
        ByteBuffer.wrap(oversized).order(ByteOrder.BIG_ENDIAN)
                .putInt(20, 8_000)
                .putInt(24, 32_002);
        return oversized;
    }
}
