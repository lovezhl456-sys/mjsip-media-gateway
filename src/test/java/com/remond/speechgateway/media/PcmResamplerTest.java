package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class PcmResamplerTest {
    @Test
    void liveUpsamplingPreservesTheInputAndSuppressesTheFiveKilohertzImage() {
        var source = ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 160; i++) {
            source.putShort((short) Math.round(12000 * Math.sin(2 * Math.PI * 3000 * i / 8000)));
        }
        byte[] audio = PcmResampler.telephoneToLive(source.array());
        assertThat(audio).hasSize(960);
        var samples = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 160; i++) {
            assertThat(samples.getShort(6 * i)).isEqualTo(source.getShort(2 * i));
        }
        double signal = magnitude(samples, 3000);
        assertThat(signal).isGreaterThan(5500);
        assertThat(magnitude(samples, 5000) / signal).isLessThan(0.04);
    }

    @Test
    void shortPacketsKeepTheirDurationAndConstantLevelWithoutNeighboringAudio() {
        for (int count = 0; count <= 32; count++) {
            var source = ByteBuffer.allocate(2 * count).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                source.putShort(Short.MIN_VALUE);
            }
            byte[] audio = PcmResampler.telephoneToLive(source.array());
            assertThat(audio).hasSize(count * 6);
            var samples = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN);
            while (samples.hasRemaining()) {
                assertThat(samples.getShort()).isEqualTo(Short.MIN_VALUE);
            }
        }
    }

    private static double magnitude(ByteBuffer samples, int frequency) {
        double real = 0;
        double imaginary = 0;
        int count = samples.capacity() / 2;
        for (int i = 0; i < count; i++) {
            double angle = 2 * Math.PI * frequency * i / 24000;
            double sample = samples.getShort(i * 2);
            real += sample * Math.cos(angle);
            imaginary += sample * Math.sin(angle);
        }
        return Math.hypot(real, imaginary) / count;
    }
}
