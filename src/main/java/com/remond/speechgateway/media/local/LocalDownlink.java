package com.remond.speechgateway.media.local;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.restcomm.media.core.rtp.RtpPacket;

/**
 * 托管的本机 9989 内线可用两条路径传同一个已发送的 PCMU 包。
 * 私有目录仅存套接字名，不保存声音；路径只从已校验的会话和协商端口派生。
 */
public final class LocalDownlink {
    private static final Path ROOT = Path.of("direct-media");
    private static final String ROLE = System.getenv("MJSIP_LOCAL_DOWNLINK");
    private static final boolean HOT = "on".equals(System.getenv("MJSIP_HOT_AUDIO"));
    private static final int PACKET = 12 + 160;

    private LocalDownlink() {}

    static Path endpoint(Path root, String id, int business, int access) {
        if (id == null || !id.matches("probe-[0-9a-f]{32}") || business < 47600 || business >= 47680
                || (business & 1) != 0 || access < 47700 || access >= 48212 || (access - 47700) % 4 != 0
                || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return null;
        return root.resolve(id.substring(6) + "-" + business + "-" + access);
    }

    public static Sender publish(String id, int business, int access) {
        if (!"publish".equals(ROLE)) return null;
        return publish(endpoint(ROOT, id, business, access), HOT);
    }

    static Sender publish(Path path, boolean dual) {
        Sender primary = bind(path);
        if (primary != null && dual) primary.partner = bind(secondary(path));
        return primary;
    }

    static Path secondary(Path path) {
        return path.resolveSibling(path.getFileName() + "-b");
    }

    public static boolean hot() {
        return HOT && "listen".equals(ROLE);
    }

    public static Receiver listen(String id, int business, int access, Selector selector) {
        if (!"listen".equals(ROLE)) return null;
        Path path = endpoint(ROOT, id, business, access);
        if (path != null && HOT) {
            String port = System.getenv("HTTP_PORT");
            if ("18279".equals(port)) path = secondary(path);
            else if (!"18278".equals(port)) return null;
        }
        return connect(path, selector);
    }

    static Sender bind(Path path) {
        if (path == null || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        ServerSocketChannel server = null;
        try {
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            server.configureBlocking(false);
            server.bind(UnixDomainSocketAddress.of(path), 1);
            return new Sender(server, path);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException unavailable) {
            release(server);
            return null;
        }
    }

    static Receiver connect(Path path, Selector selector) {
        if (path == null || Files.isSymbolicLink(path)) return null;
        SocketChannel link = null;
        try {
            link = SocketChannel.open(StandardProtocolFamily.UNIX);
            link.configureBlocking(false);
            if (!link.connect(UnixDomainSocketAddress.of(path)) && !link.finishConnect()) {
                release(link);
                return null;
            }
            if (selector != null) link.register(selector, SelectionKey.OP_READ);
            return new Receiver(link);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException unavailable) {
            release(link);
            return null;
        }
    }

    private static void release(java.nio.channels.Channel channel) {
        if (channel == null) return;
        try { channel.close(); } catch (IOException ignored) { /* 独立副本关闭不影响 SIP 和 UDP。 */ }
    }

    public static final class Sender implements AutoCloseable {
        private final ServerSocketChannel server;
        private final Path path;
        private SocketChannel peer;
        private Sender partner;
        private boolean closed;

        private Sender(ServerSocketChannel server, Path path) {
            this.server = server;
            this.path = path;
        }

        // 从 Media Core 的实际发包回调投递。只用原始 RTP 包，不在此创建第二个采样时钟或排队重试。
        public synchronized void sent(RtpPacket packet) {
            if (closed) return;
            ByteBuffer source = packet.getBuffer();
            if (source.limit() != PACKET || (source.get(0) & 255) != 128 || (source.get(1) & 127) != 0) return;
            forward(source);
            if (partner != null) partner.forward(source);
        }

        private void forward(ByteBuffer source) {
            try {
                // 同一接入位置完成重启后，下一帧切到新读端。另一条通道独立收发。
                SocketChannel next = server.accept();
                if (next != null) {
                    release(peer);
                    peer = next;
                    peer.configureBlocking(false);
                }
                if (peer != null && peer.write(source.duplicate().rewind()) != PACKET) {
                    // 不允许半包和下一包混合。慢读端自动退回原来的 RTP。
                    release(peer);
                    peer = null;
                }
            } catch (IOException failure) {
                release(peer);
                peer = null;
            }
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            if (partner != null) partner.close();
            release(peer);
            release(server);
            try { Files.deleteIfExists(path); } catch (IOException ignored) { /* 启动器会回收本批私有目录。 */ }
        }
    }

    public static final class Receiver implements AutoCloseable {
        private final SocketChannel peer;
        private final ByteBuffer frame = ByteBuffer.allocate(PACKET);

        Receiver(SocketChannel peer) { this.peer = peer; }

        /** 原备用线程不占额外 Selector。接管后将同一连接和未读完的半包交给媒体线程。 */
        public boolean attach(Selector selector) {
            try {
                peer.register(selector, SelectionKey.OP_READ);
                return true;
            } catch (IOException disconnected) {
                close();
                return false;
            }
        }

        public boolean isOpen() { return peer.isOpen(); }

        public int read(ByteBuffer target) {
            if (!peer.isOpen()) return 0;
            try {
                int n = peer.read(frame);
                if (n >= 0) {
                    if (frame.hasRemaining()) return 0;
                    target.put(frame.flip());
                    frame.clear();
                    return PACKET;
                }
            } catch (IOException closed) {
                // UDP 副本继续接听，未收齐的包一律作废。
            }
            close();
            return 0;
        }

        @Override public void close() { release(peer); }
    }
}
