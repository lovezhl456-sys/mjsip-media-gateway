package com.remond.speechgateway.sip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 仅限由工作台托管的本机无状态引擎。代次由父进程在分机就绪后原子发布。 */
@Component
@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled","active-call-enabled","managed-peer"}, havingValue = "true")
public final class ManagedPeer {
    private final Path marker;
    private final Set<String> numbers;
    private long sampled;
    private long revision;

    @Autowired
    public ManagedPeer(Environment env) {
        this(Path.of("direct-voice.epoch"),env.getRequiredProperty("gateway.direct.active-call-port",Integer.class),
                Set.of(env.getRequiredProperty("gateway.direct.active-routes",String[].class)));
    }

    ManagedPeer(Path marker, int port, Set<String> numbers) {
        if (port != 15972 || numbers.isEmpty() || !Set.of("9921","9927").containsAll(numbers))
            throw new IllegalArgumentException("Only managed loopback echo and readback may reconnect");
        this.marker = marker;
        this.numbers = Set.copyOf(numbers);
    }

    public boolean available(String number) {
        if (number == null || !numbers.contains(number)) return true;
        if (revision() == 0) return false;
        // 仅影响新接入的本地复述。ASR 或 TTS 重启不应重拨其他已接通的内线。
        return !"9927".equals(number)
                || Files.isRegularFile(marker.resolveSibling("direct-voice.ready"), LinkOption.NOFOLLOW_LINKS);
    }

    // 调用线程为 SIP 控制或状态查询线程，音频收发不读文件。多通话共享一次采样。
    synchronized long revision() {
        long now = System.nanoTime();
        if (sampled == 0 || now - sampled >= TimeUnit.MILLISECONDS.toNanos(50)) {
            sampled = now;
            revision = read();
        }
        return revision;
    }

    long read() {
        try {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker)>18) return 0;
            long value = Long.parseLong(Files.readString(marker).strip());
            return Math.max(0,value);
        } catch (IOException | NumberFormatException | SecurityException missing) {
            return 0;
        }
    }
}
