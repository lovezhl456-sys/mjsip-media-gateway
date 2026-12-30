package com.remond.speechgateway.media;

import java.util.Arrays;

/**
 * 电话与模型间的整数比例 PCM 转换。
 */
public final class PcmResampler {

    private PcmResampler() {
    }

    public static byte[] convert(byte[] pcm16le, int sourceRate, int targetRate) {
        if (pcm16le == null || (pcm16le.length & 1) != 0) {
            throw new IllegalArgumentException("PCM S16LE 必须包含完整的 16-bit 样本");
        }
        if (sourceRate == targetRate) {
            return Arrays.copyOf(pcm16le, pcm16le.length);
        }
        if (sourceRate == 16000 && targetRate == 8000) {
            return downsample16kTo8k(pcm16le);
        }
        if (sourceRate == 8000 && targetRate == 16000) {
            return upsample8kTo16k(pcm16le);
        }
        if (isSupportedRate(sourceRate) && isSupportedRate(targetRate)) {
            return convertModelRate(pcm16le, sourceRate, targetRate);
        }
        throw new IllegalArgumentException("只支持 8000、16000 和 24000 Hz");
    }

    private static byte[] downsample16kTo8k(byte[] input) {
        int samples = input.length / 2;
        byte[] output = new byte[((samples + 1) / 2) * 2];
        int target = 0;
        for (int sample = 0; sample < samples; sample += 2) {
            short first = readSample(input, sample);
            short second = sample + 1 < samples ? readSample(input, sample + 1) : first;
            writeSample(output, target++, (short) ((first + second) / 2));
        }
        return output;
    }

    private static byte[] upsample8kTo16k(byte[] input) {
        int samples = input.length / 2;
        byte[] output = new byte[input.length * 2];
        for (int sample = 0; sample < samples; sample++) {
            short current = readSample(input, sample);
            short next = sample + 1 < samples ? readSample(input, sample + 1) : current;
            writeSample(output, sample * 2, current);
            writeSample(output, sample * 2 + 1, (short) ((current + next) / 2));
        }
        return output;
    }

    private static boolean isSupportedRate(int rate) {
        return rate == 8000 || rate == 16000 || rate == 24000;
    }

    private static byte[] convertModelRate(byte[] input, int sourceRate, int targetRate) {
        int sourceSamples = input.length / 2;
        int sourceStep = sourceRate / 8000;
        int targetStep = targetRate / 8000;
        int outputSamples = (sourceSamples * targetStep + sourceStep - 1) / sourceStep;
        byte[] output = new byte[outputSamples * 2];
        for (int i = 0; i < outputSamples; i++) {
            int tick = i * sourceStep;
            int first = tick / targetStep;
            int remainder = tick % targetStep;
            int value;
            if (targetStep > sourceStep) {
                int next = Math.min(first + 1, sourceSamples - 1);
                value = (readSample(input, first) * (targetStep - remainder)
                        + readSample(input, next) * remainder) / targetStep;
            } else {
                int sum = 0;
                for (int j = 0; j < sourceStep; j++) {
                    sum += readSample(input, Math.min((tick + j) / targetStep, sourceSamples - 1));
                }
                value = sum / sourceStep;
            }
            writeSample(output, i, (short) value);
        }
        return output;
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
