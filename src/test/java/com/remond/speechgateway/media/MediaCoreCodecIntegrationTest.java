package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.restcomm.media.core.spi.dsp.Codec;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;

class MediaCoreCodecIntegrationTest {

    @ParameterizedTest(name = "Media Core {0} 编解码")
    @MethodSource("codecs")
    void mediaCoreG711CodecsProcessTwentyMillisecondLinearFrames(
            String name,
            Codec encoder,
            Codec decoder) {
        Frame linear = Memory.allocate(320);
        Frame encoded = null;
        Frame decoded = null;
        try {
            byte[] data = linear.getData();
            for (int sample = 0; sample < 160; sample++) {
                short value = (short) (Math.sin(sample * Math.PI / 20.0) * 12_000);
                data[sample * 2] = (byte) value;
                data[sample * 2 + 1] = (byte) (value >>> 8);
            }
            linear.setOffset(0);
            linear.setLength(320);
            linear.setDuration(20_000_000L);

            encoded = encoder.process(linear);
            decoded = decoder.process(encoded);

            assertThat(encoded.getLength()).isEqualTo(160);
            assertThat(encoded.getFormat().getName().toString()).isEqualToIgnoringCase(name);
            assertThat(decoded.getLength()).isEqualTo(320);
            assertThat(decoded.getFormat().getName().toString()).isEqualToIgnoringCase("linear");
            assertThat(decoded.getDuration()).isEqualTo(20_000_000L);
            assertThat(decoded.getData()).isNotEqualTo(new byte[320]);
        } finally {
            if (decoded != null) {
                decoded.recycle();
            }
            if (encoded != null) {
                encoded.recycle();
            }
            linear.recycle();
        }
    }

    @Test
    void applicationLoadsRestCommCodecImplementations() {
        assertThat(new org.restcomm.media.core.codec.g711.ulaw.Encoder().getClass().getName())
                .isEqualTo("org.restcomm.media.core.codec.g711.ulaw.Encoder");
        assertThat(new org.restcomm.media.core.codec.g711.alaw.Decoder().getClass().getName())
                .isEqualTo("org.restcomm.media.core.codec.g711.alaw.Decoder");
    }

    private static Stream<Arguments> codecs() {
        return Stream.of(
                Arguments.of(
                        "pcmu",
                        new org.restcomm.media.core.codec.g711.ulaw.Encoder(),
                        new org.restcomm.media.core.codec.g711.ulaw.Decoder()),
                Arguments.of(
                        "pcma",
                        new org.restcomm.media.core.codec.g711.alaw.Encoder(),
                        new org.restcomm.media.core.codec.g711.alaw.Decoder()));
    }
}
