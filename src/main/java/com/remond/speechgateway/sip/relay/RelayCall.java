package com.remond.speechgateway.sip.relay;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.domain.SpeechStatus;
import java.util.function.BiFunction;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** 一通电话只维护一条业务腿。两条接入按证书隔离，只有当前持有者的上行可以到达业务。 */
final class RelayCall implements SpeechBackend.Output {
    static final long STALE=120_000_000L;
    static final long RECOVER=4_000_000_000L;
    private final String pair;
    private final SpeechBackend service;
    private final Link[] links=new Link[2];
    private final boolean[] joined=new boolean[2];
    private final AtomicLong epoch=new AtomicLong(1);
    private int active=-1, switches;
    private long idleSince=-1,accepted,standby,down;
    private boolean ended;

    static final class Link {
        final int node;
        final RelayWire wire;
        volatile long generation=1;
        long last;
        boolean ready;
        Link(int node,RelayWire wire,long now) { this.node=node;this.wire=wire;this.last=now; }
    }

    RelayCall(RelayWire.Hello first,BiFunction<String,SpeechBackend.Output,SpeechBackend> factory) {
        pair=first.pair();
        service=factory.apply(first.id(),this);
    }

    synchronized Link join(int node,RelayWire.Hello hello,RelayWire wire,long now) throws IOException {
        if (ended || !pair.equals(hello.pair()) || links[node]!=null ||
                (hello.mode()=='r' && !joined[node]) || (hello.mode()=='p' && (joined[0] || joined[1])))
            throw new IOException("Media pair not available");
        var link=new Link(node,wire,now);
        links[node]=link;
        joined[node]=true;
        if (active<0) active=node;
        idleSince=-1;
        return link;
    }

    SpeechStatus status() { return service.status(); }

    synchronized boolean ready(Link link,long now) {
        if (links[link.node]!=link || ended) return false;
        link.ready=true;
        link.last=now;
        return true;
    }

    synchronized boolean input(Link link,RelayWire.Packet packet) {
        if (ended || links[link.node]!=link || !link.ready || packet.generation()<link.generation) return false;
        link.generation=packet.generation();
        // 心跳证明 TLS 连接还在，不能代替实际音频，也不能仅靠心跳夺取上行。
        if (packet.type()==RelayWire.PULSE) return false;
        if (packet.type()!=RelayWire.PCM && packet.type()!=RelayWire.DIGIT) return false;
        if (packet.type()==RelayWire.DIGIT && "0123456789*#ABCD".indexOf((char)packet.audio()[0])<0) return false;
        link.last=packet.at();
        if (active!=link.node) {
            var other=active<0 ? null : links[active];
            if (other!=null && packet.at()-other.last<STALE) {
                if (packet.type()==RelayWire.PCM) standby++;
                return false;
            }
            promote(link.node);
        }
        if (packet.type()==RelayWire.PCM) {
            accepted++;
            service.accept(epoch.get(),new PcmPacket(packet.audio(),8000,packet.at()));
            return true;
        }
        service.dtmf(Character.toString((char)packet.audio()[0]));
        return false;
    }

    private void promote(int node) {
        active=node;
        switches++;
        epoch.incrementAndGet();
        service.interrupt(epoch.get());
        System.out.println("RELAY_OWNER "+node+" "+switches);
    }

    synchronized void leave(Link link,long now,boolean normal) {
        if (links[link.node]!=link) return;
        links[link.node]=null;
        int survivor=1-link.node;
        if (links[survivor]==null) {
            active=-1;
            idleSince=normal ? now-RECOVER : now;
        } else if (active==link.node) promote(survivor);
    }

    synchronized boolean expired(long now) {
        return ended || (idleSince!=-1 && now-idleSince>=RECOVER)
                || service.status().state()==SpeechStatus.State.UNAVAILABLE;
    }

    @Override public synchronized void play(long generation,byte[] pcm,int rate) {
        if (generation!=epoch.get() || ended || rate!=8000 || pcm.length!=320) return;
        down++;
        for (var link:links) if (link!=null && link.ready)
            link.wire.offer(RelayWire.PCM,link.generation,pcm);
    }

    @Override public void transcript(long generation,String text) { }
    @Override public long interrupt(String reason) { return epoch.incrementAndGet(); }

    void close() {
        Link[] previous;
        synchronized (this) {
            if (ended) return;
            ended=true;
            previous=links.clone();
            System.out.println("RELAY_END switched="+switches+" forwarded="+accepted+" standby="+standby+" down="+down);
        }
        for (var link:previous) if (link!=null) link.wire.finish(RelayWire.END,link.generation);
        service.close();
    }
}
