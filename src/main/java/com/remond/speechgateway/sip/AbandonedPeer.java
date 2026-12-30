package com.remond.speechgateway.sip;

import com.remond.speechgateway.config.DirectPolicy;
import com.remond.speechgateway.service.SessionManager;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 两条接入均丢失时，结束本批无人接手的内线。仅限启动器私有目录和托管回环服务。 */
@Component
@ConditionalOnProperty(prefix="gateway.direct",name={"enabled","protected-seat"},havingValue="true")
final class AbandonedPeer {
    private final Path root = Path.of("direct-pairs");
    private final Set<Long> checked = new HashSet<>();
    private final DirectPolicy policy;
    private final SessionManager sessions;
    private final ManagedPeer engine;
    private final boolean business;
    private final java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();

    AbandonedPeer(DirectPolicy policy, SessionManager sessions, Optional<ManagedPeer> engine, Environment env) {
        this.policy = policy;
        this.sessions = sessions;
        this.engine = engine.orElse(null);
        business = env.getProperty("gateway.direct.managed-business", Boolean.class, false);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (engine != null || business) worker.scheduleWithFixedDelay(this::observe,1,1,TimeUnit.SECONDS);
    }

    @PreDestroy public void stop() { worker.shutdownNow(); }

    // 只在父进程确认一次退出后扫描一次对话，避开正常接管。没有退出凭证时不碰租约。
    private void observe() {
        if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) return;
        try (var exits = Files.newDirectoryStream(root,"exited-*")) {
            for (Path file:exits) {
                String name=file.getFileName().toString();
                if (!name.matches("exited-[1-9][0-9]{0,9}") || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) continue;
                long pid=Long.parseLong(name.substring(7));
                if (checked.add(pid)) worker.schedule(()->sweep(pid),3,TimeUnit.SECONDS);
            }
        } catch (IOException | DirectoryIteratorException ignored) {
            // 退出时私有目录可能已回收。
        }
    }

    private void sweep(long pid) {
        if (!sessions.isRunning() || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths=Files.newDirectoryStream(root,"probe-*")) {
            for (Path path:paths) {
                if (worker.isShutdown()) return;
                String key=path.getFileName().toString();
                if (!key.matches("probe-[0-9a-f]{32}-[0-9a-f]{32}") || !Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)
                        || sessions.find(key.substring(0,38)).isPresent()) continue;
                try {
                    Path desc=path.resolve("dialog");
                    if (!Files.isRegularFile(desc,LinkOption.NOFOLLOW_LINKS) || Files.size(desc)>512) continue;
                    String route=Files.readString(desc,StandardCharsets.US_ASCII).split("\n",2)[0];
                    boolean local=engine!=null && policy.activeRoutes().contains(route);
                    if (!local && !(business && policy.javaRoutes().contains(route))) continue;
                    var pair=new PeerHandoff(root,key.substring(0,38),route,"s-"+key.substring(39));
                    var saved=pair.read();
                    if (saved.owner()!=pid || saved.revision()!=(local?engine.revision():1L)) continue;
                    if (retire(root,pair,saved,route,local?15972:15980))
                        org.slf4j.LoggerFactory.getLogger(AbandonedPeer.class).info("Released unclaimed local leg on {}",route);
                } catch (IOException | IllegalArgumentException | OverlappingFileLockException ignored) {
                    // 健康进程持有、同步接管、已释放或状态不完整时都跳过。
                }
            }
        } catch (IOException | DirectoryIteratorException ignored) {
            // 只处理当前批次。
        }
    }

    static boolean retire(Path root, PeerHandoff pair, PeerHandoff.Binding saved, String route, int target)
            throws IOException {
        if ((target!=15972 && target!=15980) || !route.matches("[0-9]{4}") ||
                !Files.isRegularFile(root.resolve("exited-"+saved.owner()),LinkOption.NOFOLLOW_LINKS)
                || ProcessHandle.of(saved.owner()).map(ProcessHandle::isAlive).orElse(false)) return false;
        try (var lease=pair.openLease(saved); var lock=lease.tryLock()) {
            if (lock==null || !pair.read().equals(saved)) return false;
            try (var socket=new DatagramSocket(new InetSocketAddress("127.0.0.1",saved.sip()))) {
                socket.connect(new InetSocketAddress("127.0.0.1",target));
                socket.setSoTimeout(60);
                // 与正常接管竞争同一个一次性认领文件。只能按原对话发 BYE，绝不重拨。
                pair.claim(saved.owner());
                try {
                    pair.reservePorts(saved.rtp(),true);
                    var dialog=new LoopbackDialog(socket,route,target,saved);
                    dialog.ack=dialog.request("ACK","-ack","");
                    dialog.hangup();
                    return true;
                } finally { pair.release(); }
            }
        }
    }
}
