package com.remond.speechgateway.provider.atd.ack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;

/** 从近端最后发声开始计时。电话接通时读取一次，进行中的通话不会改变等待策略。 */
record CueTiming(int afterMs) {
    static final int DEFAULT_MS=3200;
    static final int MAX_MS=18_000;
    static final String SETTING="MJSIP_ATD_ACK_AFTER_MS";
    static final String MANAGED_FILE="MJSIP_ATD_ACK_AFTER_FILE";
    private static final long MIN_AFTER_COMMIT_MS=450;

    CueTiming {
        if (afterMs<1 || afterMs>MAX_MS) throw new IllegalArgumentException("承接语等待毫秒数超出范围");
    }

    long delay(long quietMs) {
        // 不能在话轮确认之前播放。保留刚提交时给首句和已就绪音频的让行时间。
        return Math.max(MIN_AFTER_COMMIT_MS,afterMs-Math.max(0,quietMs));
    }

    static CueTiming load(Map<String,String> env) throws IOException {
        String direct=env.get(SETTING), file=env.get(MANAGED_FILE);
        if (file==null) return direct==null ? new CueTiming(DEFAULT_MS) : parse(direct);
        Path path=Path.of(file);
        if (direct!=null || !path.isAbsolute()) throw new IOException("承接语等待配置冲突或路径不完整");
        BasicFileAttributes attr;
        try {
            attr=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return new CueTiming(DEFAULT_MS);
        }
        if (!attr.isRegularFile() || attr.size()>16) throw new IOException("无效的承接语等待文件");
        try (var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes=in.readNBytes(17);
            if (bytes.length>16) throw new IOException("承接语等待配置过长");
            return parse(new String(bytes,StandardCharsets.US_ASCII).strip());
        }
    }

    private static CueTiming parse(String text) {
        if (!text.matches("[1-9][0-9]{0,4}")) throw new IllegalArgumentException("请使用整毫秒配置承接语等待");
        return new CueTiming(Integer.parseInt(text));
    }
}
