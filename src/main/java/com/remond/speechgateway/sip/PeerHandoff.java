package com.remond.speechgateway.sip;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 双实例的本机内线交接。每通独立的临时目录，只有托管进程被父进程确认退出后才能接手。
 * 两侧各自协商浏览器加密连接，这里仅保存同机普通 SIP/PCMU 内线的定位信息和媒体进度。
 */
final class PeerHandoff {
    record Binding(long owner, long revision, int sip, int rtp, int remote,
                   boolean events, String call, String branch, String tag, int ssrc, long next) {
        Binding {
            if (owner <= 0 || revision <= 0 || !validPort(sip) || !validPort(rtp) || !validPort(remote)
                    || (rtp & 1) != 0 || !UUID.fromString(call).toString().equals(call)
                    || !branch.matches("z9hG4bK[0-9a-f-]{36}") || !tag.matches("[A-Za-z0-9_.+-]{1,128}")) {
                throw new IllegalArgumentException("Invalid dialog state");
            }
        }
        private static boolean validPort(int port) { return port >= 1024 && port <= 65534; }
    }

    // 同机两进程中只有一个对端。全机共享退出标志采样，避免每通都高频访问文件。
    private static long seenOwner;
    private static long lastCheck;
    private static boolean gone;

    private static synchronized boolean gone(long owner, Path dead) {
        long now = System.nanoTime();
        if (owner != seenOwner || now - lastCheck >= 2_000_000) {
            seenOwner = owner;
            lastCheck = now;
            gone = Files.isRegularFile(dead, LinkOption.NOFOLLOW_LINKS)
                    && !ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false);
        }
        return gone;
    }

    private final String route;
    private final boolean standby;
    private final Path folder;
    private final Path root;
    private boolean owns;
    private Path reservation;

    PeerHandoff(Path root, String id, String route, String ticket) {
        if (!id.matches("probe-[a-f0-9]{32}") || !ticket.matches("[ps]-[a-f0-9]{32}")
                || !route.matches("[0-9]{4}")) throw new IllegalArgumentException();
        this.root = root;
        this.route = route;
        this.folder = root.resolve(id + "-" + ticket.substring(2));
        this.standby = ticket.charAt(0) == 's';
    }

    boolean standby() { return standby; }

    void reserve() throws IOException {
        Files.createDirectory(folder);
        owns = true;
    }

    static final int BIDIRECTIONAL_CLOCK = Long.BYTES + Integer.BYTES;

    private int clockBytes() {
        return "9989".equals(route) ? BIDIRECTIONAL_CLOCK : Long.BYTES;
    }

    // 同一批次运行同一包。9989 另存已接收的包号，接管原对话时才读回，其他内线保持原格式。
    void publish(LoopbackDialog dialog, PeerAudio audio, int remote, boolean events, long revision) throws IOException {
        if (!owns) throw new IOException("No transfer slot");
        try (var file = FileChannel.open(folder.resolve("clock"), StandardOpenOption.CREATE,
                StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            audio.checkpoint(file.map(FileChannel.MapMode.READ_WRITE, 0, clockBytes()));
        }
        String values = String.join("\n", route, Long.toString(ProcessHandle.current().pid()), Long.toString(revision),
                Integer.toString(dialog.socket.getLocalPort()), Integer.toString(audio.port()), Integer.toString(remote),
                events ? "1" : "0", dialog.call, dialog.branch, dialog.remoteTag, Integer.toString(audio.ssrc()));
        var tmp = folder.resolve("publishing");
        Files.writeString(tmp, values, StandardCharsets.US_ASCII);
        Files.move(tmp,folder.resolve("dialog"),java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    Binding read() throws IOException {
        var path = folder.resolve("dialog");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 512) throw new IOException();
        var field = Files.readString(path, StandardCharsets.US_ASCII).split("\n", -1);
        if (field.length != 11 || !route.equals(field[0]) || !field[6].matches("[01]")) throw new IOException();
        Path clock=folder.resolve("clock");
        if (!Files.isRegularFile(clock,LinkOption.NOFOLLOW_LINKS) || Files.size(clock)!=clockBytes())
            throw new IOException("Invalid media clock");
        byte[] bytes = Files.readAllBytes(clock);
        if (bytes.length != clockBytes()) throw new IOException();
        try {
            var state = new Binding(Long.parseLong(field[1]), Long.parseLong(field[2]), Integer.parseInt(field[3]),
                    Integer.parseInt(field[4]), Integer.parseInt(field[5]), field[6].equals("1"),
                    field[7], field[8], field[9], Integer.parseInt(field[10]), ByteBuffer.wrap(bytes).getLong());
            if (state.owner == ProcessHandle.current().pid()) throw new IOException();
            return state;
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid transfer descriptor");
        }
    }

    // 启用兜底释放时，存活的备用连接从等待到完成独占认领一直保护原端口租约。
    Binding awaitGuarded(Binding first, AtomicBoolean closing) throws IOException, InterruptedException {
        return awaitGuarded(first,closing,null);
    }

    Binding awaitGuarded(Binding first, AtomicBoolean closing, Runnable pump) throws IOException, InterruptedException {
        try (var lease = openLease(first); var lock = lease.tryLock()) {
            if (lock == null) throw new IOException("Peer lease in use");
            return awaitExit(first,closing,pump);
        } catch (java.nio.channels.OverlappingFileLockException duplicate) {
            throw new IOException("Duplicate waiting peer");
        }
    }

    FileChannel openLease(Binding binding) throws IOException {
        if (!standby || !PeerSockets.validGroup(binding)) throw new IOException("Incorrect local port group");
        Path lease=root.resolve("ports-"+binding.rtp);
        if (!Files.isRegularFile(lease,LinkOption.NOFOLLOW_LINKS) || Files.size(lease)>96
                || !Files.readString(lease,StandardCharsets.US_ASCII).equals(folder.getFileName().toString()))
            throw new IOException("Unexpected lease");
        return FileChannel.open(lease,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
    }

    Binding awaitExit(Binding first, AtomicBoolean closing) throws IOException, InterruptedException {
        return awaitExit(first,closing,null);
    }

    private Binding awaitExit(Binding first, AtomicBoolean closing, Runnable pump) throws IOException, InterruptedException {
        Path dead = root.resolve("exited-" + first.owner);
        long checkAt = 0;
        while (!closing.get()) {
            long now = System.nanoTime();
            if (now - checkAt >= 100_000_000 || checkAt == 0) {
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return null;
                checkAt = now;
            }
            if (gone(first.owner, dead)) {
                var current = read();
                if (current.owner != first.owner) throw new IOException();
                claim(current.owner);
                return current;
            }
            if (pump != null) pump.run();
            Thread.sleep(3);
        }
        return null;
    }

    // 每次退出单独认领一次，禁止两个后继者同时持有原 SIP 和 RTP 端口。
    void claim(long previous) throws IOException {
        if (previous <= 0 || owns || !standby) throw new IOException("Invalid claimant");
        Files.createFile(folder.resolve("claim-" + previous));
        owns = true;
        Files.writeString(folder.resolve("taken"), Long.toString(previous), StandardCharsets.US_ASCII);
    }

    // 租约跨接入进程退出窗口保留。同批新呼叫即使抢先拿到调度，也不能占用原对话的端口。
    boolean reservePorts(int rtp, boolean restoring) throws IOException {
        if (!owns || reservation != null) throw new IOException("Invalid lease owner");
        Path file = root.resolve("ports-" + rtp);
        String id = folder.getFileName().toString();
        if (restoring) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != id.length()
                    || !Files.readString(file, StandardCharsets.US_ASCII).equals(id))
                throw new IOException("No matching port reservation");
        } else {
            try {
                Files.writeString(file,id,StandardCharsets.US_ASCII,StandardOpenOption.CREATE_NEW);
            } catch (java.nio.file.FileAlreadyExistsException used) {
                return false;
            }
        }
        reservation = file;
        return true;
    }

    void releasePorts() throws IOException {
        if (!owns || reservation == null) return;
        if (Files.isRegularFile(reservation, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(reservation, StandardCharsets.US_ASCII).equals(folder.getFileName().toString()))
            Files.delete(reservation);
        reservation = null;
    }

    void release() {
        if (!owns) return;
        try {
            releasePorts();
            for (var name : new String[]{"dialog","publishing","clock","taken"}) Files.deleteIfExists(folder.resolve(name));
            try (var claims = Files.newDirectoryStream(folder, "claim-*")) {
                for (Path entry : claims) {
                    if (entry.getFileName().toString().matches("claim-[0-9]+")) Files.deleteIfExists(entry);
                }
            }
            Files.deleteIfExists(folder);
        } catch (IOException ignored) {
            // 归属本次启动的非公开目录，退出时由启动器收尾。
        }
        owns = false;
    }
}
