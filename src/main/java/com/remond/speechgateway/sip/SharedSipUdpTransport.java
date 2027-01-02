package com.remond.speechgateway.sip;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.mjsip.sip.message.SipMessage;
import org.mjsip.sip.provider.ConnectionId;
import org.mjsip.sip.provider.SipTransport;
import org.mjsip.sip.provider.SipTransportListener;
import org.mjsip.sip.provider.UdpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.zoolu.net.IpAddress;
import org.zoolu.net.SocketAddress;
import org.zoolu.net.UdpPacket;
import org.zoolu.net.UdpSocket;

/** The server owns the socket. Each MjSIP provider uses this facade for outbound UDP. */
final class SharedSipUdpTransport implements SipTransport, SipTransportListener, AutoCloseable {
    CallTrace tracing = CallTrace.OFF;
    private static final Logger LOGGER = LoggerFactory.getLogger(SharedSipUdpTransport.class);

    private final IpAddress bindAddress;
    private final int port;
    private final ScheduledThreadPoolExecutor recoveryExecutor = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "mjsip-udp-recovery");
        thread.setDaemon(true);
        return thread;
    });
    private volatile ListeningSocket socket;
    private UdpTransport udp;
    private Consumer<SipMessage> receiver;
    private volatile boolean closed;

    SharedSipUdpTransport(int port, IpAddress bindAddress) throws IOException {
        this.bindAddress = bindAddress;
        socket = new ListeningSocket(port, bindAddress);
        this.port = socket.getLocalPort();
        recoveryExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    synchronized void start(Consumer<SipMessage> receiver) {
        this.receiver = receiver;
        attach(socket);
    }

    synchronized void beginDrain() {
        // Serializes with ingress so shard cleanup can run behind every admitted message.
        receiver = null;
        recoveryExecutor.shutdown();
    }

    boolean isBound() {
        UdpSocket current = socket;
        return current != null && current.getLocalPort() == port;
    }

    boolean isClosed() {
        return closed;
    }

    @Override public String getProtocol() { return "udp"; }
    @Override public int getLocalPort() { return port; }

    @Override
    public void setListener(SipTransportListener listener) {
        // Inbound messages are dispatched by Call-ID instead of going to the last registered provider.
    }

    @Override
    public void halt() {
        // Detaching a provider does not close the shared socket.
    }

    @Override
    public ConnectionId sendMessage(SipMessage msg, IpAddress destination, int port, int ttl) throws IOException {
        UdpSocket current = socket;
        if (current == null) {
            throw new IOException("SIP UDP transport unavailable");
        }
        current.send(new UdpPacket(msg.getBytes(), destination, port));
        tracing.signal("udp","out",msg);
        return null;
    }

    @Override
    public synchronized void onReceivedMessage(SipTransport transport, SipMessage msg) {
        if (udp == transport && receiver != null) {
            tracing.signal("udp","in",msg);
            receiver.accept(msg);
        }
    }

    @Override
    public synchronized void onTransportTerminated(SipTransport transport, Exception error) {
        if (udp != transport) {
            return;
        }
        closeSocket();
        if (receiver != null) {
            LOGGER.warn("MjSIP UDP receiver stopped, retrying bind on port {}", port, error);
            scheduleRecovery();
        }
    }

    private void scheduleRecovery() {
        recoveryExecutor.schedule(this::recover, 1, TimeUnit.SECONDS);
    }

    private synchronized void recover() {
        if (receiver == null) {
            return;
        }
        try {
            attach(new ListeningSocket(port, bindAddress));
            LOGGER.info("MjSIP UDP rebound on port {}", port);
        } catch (IOException error) {
            LOGGER.warn("MjSIP UDP could not rebind on port {}", port, error);
            scheduleRecovery();
        }
    }

    // Called with the transport monitor held, including while the receiver is started.
    private void attach(ListeningSocket opened) {
        try {
            UdpTransport transport = new UdpTransport(opened);
            transport.setListener(this);
            udp = transport;
            socket = opened;
        } catch (RuntimeException | Error error) {
            opened.close();
            throw error;
        } finally {
            opened.listenerInstalled.countDown();
        }
    }

    @Override
    public synchronized void close() {
        beginDrain();
        closed = true;
        closeSocket();
    }

    private void closeSocket() {
        udp = null;
        UdpSocket current = socket;
        socket = null;
        if (current != null) {
            current.close();
        }
    }

    @Override public void onIncomingTransportConnection(SipTransport transport, SocketAddress remote) {}
    @Override public void onTransportConnectionTerminated(SipTransport transport, SocketAddress remote, Exception error) {}

    // MjSIP starts its receiver in the constructor. Wait once before its first read so the listener is visible.
    private static final class ListeningSocket extends UdpSocket {
        private final CountDownLatch listenerInstalled = new CountDownLatch(1);
        private boolean receiving;

        private ListeningSocket(int port, IpAddress bindAddress) throws IOException {
            super(port, bindAddress);
        }

        @Override
        public void receive(UdpPacket packet) throws IOException {
            if (!receiving) {
                try {
                    listenerInstalled.await();
                } catch (InterruptedException error) {
                    // UdpProvider treats InterruptedIOException as a receive timeout and retries.
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted before the SIP UDP listener was installed", error);
                }
                receiving = true;
            }
            super.receive(packet);
        }
    }
}
