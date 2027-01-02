package com.remond.speechgateway.config;

/** G.711 每帧 20 ms，十帧队列按首尾时间差启动，保留两帧乱序余量。 */
public record BufferPolicy(String profile, int requestedMs, String source) {
    public static final int PACKET_MS = 20;
    public static final int CAPACITY = 10;
    public static final int LIMIT = (CAPACITY - 1 - 2) * PACKET_MS;

    public BufferPolicy {
        if (requestedMs < 0 || requestedMs > LIMIT)
            throw new IllegalArgumentException("RTP 收包缓冲须在 0–140 毫秒内，十帧队列需预留两帧。");
    }

    public static BufferPolicy resolve(String profile, Integer ms, int fallback, String source) {
        if (profile == null || profile.isBlank()) profile = ms == null ? "inherit" : "custom";
        if (!profile.equals("custom") && ms != null)
            throw new IllegalArgumentException("固定策略不能同时填写自定义毫秒数");
        int value = switch (profile) {
            case "inherit" -> fallback;
            case "local" -> 20;
            case "lan" -> 60;
            case "wan" -> 100;
            case "custom" -> {
                if (ms == null) throw new IllegalArgumentException("缺少自定义缓冲值");
                yield ms;
            }
            default -> throw new IllegalArgumentException("未知媒体缓冲策略");
        };
        return new BufferPolicy(profile, value, profile.equals("inherit") ? "global" : source);
    }

    public int spanMs() { return Math.max(1, Math.ceilDiv(requestedMs, PACKET_MS)) * PACKET_MS; }
    public int frames() { return spanMs() / PACKET_MS + 1; }
}
