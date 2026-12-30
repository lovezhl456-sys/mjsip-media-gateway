package com.remond.speechgateway.sip.relay;

import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.IOException;
import java.net.SocketException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** 独立业务节点的配对媒体入口。只接受认证过的两个接入身份，不使用跨主机文件锁。 */
public final class RelayHub implements AutoCloseable {
    private static final int LIMIT=40;
    private final RelayTls tls;
    private final SSLServerSocket listener;
    private final BiFunction<String,SpeechBackend.Output,SpeechBackend> factory;
    private final Map<String,RelayCall> calls=new LinkedHashMap<>();
    private final LinkedHashMap<String,Long> retired=new LinkedHashMap<>();
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(0,2*LIMIT+4,12,TimeUnit.SECONDS,new SynchronousQueue<>());
    private final java.util.concurrent.ScheduledExecutorService cleaner=Executors.newSingleThreadScheduledExecutor();
    private volatile boolean closed;

    public RelayHub(Path identity,BiFunction<String,SpeechBackend.Output,SpeechBackend> service)
            throws IOException,GeneralSecurityException {
        tls=new RelayTls(identity,true);
        listener=tls.bind();
        factory=service;
    }

    public void listen() throws IOException {
        cleaner.scheduleWithFixedDelay(this::retire,100,100,TimeUnit.MILLISECONDS);
        System.out.println("RELAY_READY");
        while (!closed) {
            try {
                SSLSocket socket=(SSLSocket)listener.accept();
                try { workers.execute(()->handle(socket)); }
                catch (RejectedExecutionException full) { socket.close(); }
            } catch (SocketException ended) {
                if (!closed) throw ended;
            }
        }
    }

    private record Binding(RelayCall call,RelayCall.Link link) {}

    private synchronized Binding join(RelayWire.Hello hello,int node,RelayWire wire) throws IOException {
        if (closed) throw new IOException("Relay closing");
        var entry=calls.get(hello.id());
        if (entry==null) {
            if (hello.mode()!='p' || calls.size()>=LIMIT || retired.containsKey(hello.id()))
                throw new IOException("Pair not available");
            entry=new RelayCall(hello,factory);
            calls.put(hello.id(),entry);
            System.out.println("RELAY_OPEN "+node);
        } else if (entry.expired(System.nanoTime())) throw new IOException("Call ended");
        return new Binding(entry,entry.join(node,hello,wire,System.nanoTime()));
    }

    private void handle(SSLSocket socket) {
        Binding binding=null;
        boolean normal=false;
        try (socket) {
            int node=tls.authenticate(socket);
            try (var wire=new RelayWire(socket)) {
                var hello=wire.readHello();
                try { binding=join(hello,node,wire); }
                catch (IOException invalid) { wire.respond(RelayWire.REFUSED); return; }
                var call=binding.call();
                var link=binding.link();
                long start=System.nanoTime();
                while (!closed && call.status().state()==SpeechStatus.State.CONNECTING &&
                        System.nanoTime()-start<5_000_000_000L) Thread.sleep(10);
                if (call.status().state()!=SpeechStatus.State.READY || !call.ready(link,System.nanoTime())) {
                    wire.respond(RelayWire.REFUSED);
                    return;
                }
                wire.respond(RelayWire.READY);
                wire.start(()->link.generation);
                System.out.println("RELAY_CONNECTED "+node+" "+hello.mode());
                while (!closed) {
                    var packet=wire.read();
                    if (packet.type()==RelayWire.BYE) { normal=true;return; }
                    if (packet.type()==RelayWire.END) return;
                    call.input(link,packet);
                }
            }
        } catch (IOException | IllegalArgumentException disconnected) {
            // 分区和鉴权失败都不记录报文、票据、地址或证书字段。
            System.out.println(binding==null ? "RELAY_REFUSED" : "RELAY_OFFLINE");
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        } finally {
            if (binding!=null) binding.call().leave(binding.link(),System.nanoTime(),normal);
        }
    }

    private void retire() {
        var toClose=new ArrayList<RelayCall>();
        synchronized(this) {
            long now=System.nanoTime();
            retired.values().removeIf(ended->now-ended>60_000_000_000L);
            var it=calls.entrySet().iterator();
            while (it.hasNext()) {
                var item=it.next();
                if (item.getValue().expired(now)) {
                    toClose.add(item.getValue());
                    retired.put(item.getKey(),now);
                    if (retired.size()>2048) retired.remove(retired.keySet().iterator().next());
                    it.remove();
                }
            }
        }
        toClose.forEach(RelayCall::close);
    }

    @Override public void close() {
        ArrayList<RelayCall> remaining;
        synchronized (this) {
            if (closed) return;
            closed=true;
            remaining=new ArrayList<>(calls.values());
            calls.clear();
        }
        try { listener.close(); } catch (IOException ignored) { }
        cleaner.shutdownNow();
        remaining.forEach(RelayCall::close);
        workers.shutdownNow();
    }
}
