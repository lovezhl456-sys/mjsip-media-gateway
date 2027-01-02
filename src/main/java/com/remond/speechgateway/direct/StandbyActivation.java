package com.remond.speechgateway.direct;

import com.remond.speechgateway.routing.DirectPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 只在托管的预备进程启用。完成容器初始化后，在媒体、SIP 和 Web 服务启动之前等待父进程。 */
@Component
@ConditionalOnProperty(name = "gateway.direct.standby-for")
final class StandbyActivation implements SmartLifecycle {
    private final long previous;
    private final String instance;
    private boolean activated;
    private volatile boolean running;

    StandbyActivation(DirectPolicy policy, Environment env) {
        previous = env.getRequiredProperty("gateway.direct.standby-for", Long.class);
        instance = policy.instance();
        if (previous <= 0 || policy.partner() == 0 || instance.isEmpty())
            throw new IllegalArgumentException("Standby requires a paired local process");
    }

    @Override public int getPhase() { return Integer.MIN_VALUE; }

    @Override public synchronized void start() {
        if (!activated) {
            try {
                await(Path.of("direct-pairs"),instance,previous,System.in);
            } catch (IOException failed) {
                throw new IllegalStateException("Local standby activation refused",failed);
            }
            activated = true;
        }
        running = true;
    }

    // 私有管道传来启用指令后还要验证退出证明。断管、错误指令或旧进程仍在时一律终止。
    static void await(Path root, String instance, long previous, InputStream pipe) throws IOException {
        if (!instance.matches("[0-9a-f]{32}") || previous <= 0 || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid standby identity");
        Path ready = root.resolve("warm-" + instance);
        Files.writeString(ready,Long.toString(ProcessHandle.current().pid()),StandardCharsets.US_ASCII,
                StandardOpenOption.CREATE_NEW);
        try {
            if (pipe.read() != 'A'
                    || !Files.isRegularFile(root.resolve("exited-"+previous),LinkOption.NOFOLLOW_LINKS)
                    || ProcessHandle.of(previous).map(ProcessHandle::isAlive).orElse(false))
                throw new IOException("No confirmed handoff");
        } finally {
            Files.deleteIfExists(ready);
        }
    }

    @Override public void stop() { running = false; }
    @Override public boolean isRunning() { return running; }
}
