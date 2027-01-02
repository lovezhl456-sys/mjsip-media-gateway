package com.remond.speechgateway.media;

import com.remond.speechgateway.media.signal.StreamingResampler;

/**
 * 电话与模型间的整数比例 PCM 转换。
 */
public final class PcmResampler {

    private PcmResampler() {
    }

    /** 单段转换。连续媒体使用独占的 StreamingResampler。 */
    public static byte[] convert(byte[] pcm16le, int sourceRate, int targetRate) {
        return StreamingResampler.segment(pcm16le, sourceRate, targetRate);
    }

    /**
     * Three-phase windowed-sinc interpolation for the 8 kHz telephone input of Live.
     * Each 20 ms packet is self-contained so a cut needs no filter flush or lookahead.
     */
    public static byte[] telephoneToLive(byte[] input) {
        if (input == null || (input.length & 1) != 0) {
            throw new IllegalArgumentException("Expected complete 16-bit telephone samples");
        }
        int samples = input.length / 2;
        byte[] output = new byte[Math.multiplyExact(input.length, 3)];
        for (int i = 0; i < samples; i++) {
            short current = readSample(input, i);
            writeSample(output, 3 * i, current);
            // Shorten the kernel at a packet edge; never read samples from another turn.
            int radius = Math.min(LiveFilter.RADIUS, Math.min(i + 1, samples - 1 - i));
            if (radius < 2) {
                short next = readSample(input, Math.min(i + 1, samples - 1));
                writeSample(output, 3 * i + 1, (short) ((2 * current + next) / 3));
                writeSample(output, 3 * i + 2, (short) ((current + 2 * next) / 3));
            } else {
                for (int phase = 1; phase <= 2; phase++) {
                    double sum = 0;
                    double[] weights = LiveFilter.WEIGHTS[radius][phase - 1];
                    for (int k = 0; k < weights.length; k++) {
                        sum += weights[k] * readSample(input, i - radius + 1 + k);
                    }
                    long sample = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sum)));
                    writeSample(output, 3 * i + phase, (short) sample);
                }
            }
        }
        return output;
    }

    private static final class LiveFilter {
        static final int RADIUS = 16;
        static final double[][][] WEIGHTS = weights();

        private static double[][][] weights() {
            double[][][] table = new double[RADIUS + 1][2][];
            for (int radius = 2; radius <= RADIUS; radius++) {
                for (int phase = 1; phase <= 2; phase++) {
                    double[] filter = new double[2 * radius];
                    double total = 0;
                    for (int k = 0; k < filter.length; k++) {
                        double x = Math.PI * (k - radius + 1 - phase / 3.0);
                        double window = 0.42 + 0.5 * Math.cos(x / radius) + 0.08 * Math.cos(2 * x / radius);
                        filter[k] = (Math.sin(x) / x) * window;
                        total += filter[k];
                    }
                    for (int k = 0; k < filter.length; k++) {
                        filter[k] /= total;
                    }
                    table[radius][phase - 1] = filter;
                }
            }
            return table;
        }
    }

    private static short readSample(byte[] data, int index) {
        int offset = index * 2;
        return (short) ((data[offset] & 0xff) | (data[offset + 1] << 8));
    }

    private static void writeSample(byte[] data, int index, short value) {
        int offset = index * 2;
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
    }
}
