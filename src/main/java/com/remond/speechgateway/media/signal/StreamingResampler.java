package com.remond.speechgateway.media.signal;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每个方向、每个媒体代次独占一份延迟线。整数相位，任意分块与整段处理结果相同。
 * Blackman 窗 sinc，固定 2.5 ms 群延迟，8 kHz 电话截止频率 3.7 kHz。
 */
public final class StreamingResampler {
    private static final ConcurrentHashMap<Integer, Kernel> FILTERS = new ConcurrentHashMap<>();
    private record Kernel(int up, int down, double[][] weights) {}

    private Kernel kernel;
    private int source, target, phase, cursor;
    private short[] history;

    public void reset() {
        kernel = null;
        history = null;
        phase = cursor = source = target = 0;
    }

    public byte[] convert(byte[] pcm, int from, int to) {
        if (pcm == null || (pcm.length & 1) != 0 || !supported(from) || !supported(to))
            throw new IllegalArgumentException("需要完整 PCM16LE，支持 8、16、24、48 kHz");
        if (from == to) {
            reset();
            return pcm.clone();
        }
        if (pcm.length == 0) return new byte[0];
        if (from != source || to != target) {
            reset();
            source = from;
            target = to;
            kernel = FILTERS.computeIfAbsent(from * 100 + to / 1000, ignored -> design(from, to));
            history = new short[2 * kernel.weights[0].length];
            // 常值延拓，避免首个样本非零时引入人为阶跃。
            Arrays.fill(history, read(pcm, 0));
        }
        int up = kernel.up, down = kernel.down;
        int size = Math.toIntExact(Math.ceilDiv((long) (pcm.length / 2) * up - phase, down));
        byte[] out = new byte[Math.multiplyExact(size, 2)];
        int pos = 0, taps = history.length / 2;
        for (int i = 0; i < pcm.length; i += 2) {
            if (--cursor < 0) cursor = taps - 1;
            history[cursor] = history[cursor + taps] = read(pcm, i);
            while (phase < up) {
                double[] coeff = kernel.weights[phase];
                double sum = 0;
                for (int k = 0; k < taps; k++) sum += coeff[k] * history[cursor + k];
                int y = (int) Math.clamp(Math.round(sum), Short.MIN_VALUE, Short.MAX_VALUE);
                out[pos++] = (byte) y;
                out[pos++] = (byte) (y >> 8);
                phase += down;
            }
            phase -= up;
        }
        return out;
    }

    /** 单段素材已完整可用，利用段尾延拓补回群延迟，让参考音与原始采样坐标对齐。 */
    public static byte[] segment(byte[] pcm, int from, int to) {
        StreamingResampler filter = new StreamingResampler();
        if (pcm == null || pcm.length < 2 || from == to || !supported(from) || !supported(to)
                || (pcm.length & 1) != 0) return filter.convert(pcm, from, to);
        int padding = from / 400;
        byte[] extended = Arrays.copyOf(pcm, Math.addExact(pcm.length, padding * 2));
        for (int i = pcm.length; i < extended.length; i += 2) {
            extended[i] = pcm[pcm.length - 2];
            extended[i + 1] = pcm[pcm.length - 1];
        }
        byte[] result = filter.convert(extended, from, to);
        return Arrays.copyOfRange(result, to / 200, result.length);
    }

    private static boolean supported(int rate) {
        return rate == 8000 || rate == 16000 || rate == 24000 || rate == 48000;
    }

    private static short read(byte[] data, int i) {
        return (short) ((data[i] & 255) | data[i + 1] << 8);
    }

    private static Kernel design(int from, int to) {
        int divisor = from, v = to;
        while (v != 0) {
            int n = divisor % v;
            divisor = v;
            v = n;
        }
        int radius = from / 400;
        double bandwidth = (Math.min(from, to) - 600.0) / from;
        double[][] phases = new double[to / divisor][2 * radius + 1];
        for (int p = 0; p < phases.length; p++) {
            double[] taps = phases[p];
            double total = 0;
            for (int i = 0; i < taps.length; i++) {
                double distance = i - radius + p / (double) phases.length;
                if (Math.abs(distance) >= radius) continue;
                double angle = Math.PI * distance;
                double window = .42 + .5 * Math.cos(angle / radius) + .08 * Math.cos(2 * angle / radius);
                taps[i] = window * (distance == 0 ? bandwidth : Math.sin(angle * bandwidth) / angle);
                total += taps[i];
            }
            for (int i = 0; i < taps.length; i++) taps[i] /= total;
        }
        return new Kernel(to / divisor, from / divisor, phases);
    }
}
