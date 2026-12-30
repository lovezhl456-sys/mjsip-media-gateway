package com.remond.speechgateway.sip;

import com.remond.speechgateway.provider.SpeechBackend;
import java.io.IOException;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 只为可接管的本机内线固定一组 RTP、RTCP、SIP 端口。单实例继续使用系统分配。 */
record PeerSockets(DatagramSocket sip, PeerAudio media) implements AutoCloseable {
    static final int FIRST = 47700;
    static final int SLOTS = 128;
    private static final AtomicInteger NEXT = new AtomicInteger(ThreadLocalRandom.current().nextInt(SLOTS));

    static boolean validGroup(PeerHandoff.Binding saved) {
        int base=saved.rtp();
        return base>=FIRST && base<FIRST+SLOTS*4 && (base-FIRST)%4==0 && saved.sip()==base+2;
    }

    static PeerSockets open(SpeechBackend.Output out, AtomicLong generation, PeerHandoff pair,
                            PeerHandoff.Binding saved, AtomicBoolean closing) throws IOException, InterruptedException {
        if (pair == null) {
            if (saved != null) throw new IOException("Unpaired dialog");
            return bind(out,generation,null,0);
        }
        if (saved == null) {
            // 同一内线的托管引擎重启时才重新选端口。上一轮的套接字此时已关闭。
            pair.releasePorts();
            int start = Math.floorMod(NEXT.getAndIncrement(), SLOTS);
            for (int i=0; i<SLOTS && !closing.get(); i++) {
                int base = FIRST + 4 * ((start+i) % SLOTS);
                if (!pair.reservePorts(base,false)) continue;
                try {
                    return bind(out,generation,null,base);
                } catch (BindException busy) {
                    pair.releasePorts();
                }
            }
            throw new BindException("No free local peer ports");
        }
        int base = saved.rtp();
        if (!validGroup(saved))
            throw new IOException("Invalid port group");
        pair.reservePorts(base,true);
        // 仅允许确认原进程退出并独占认领的接手方短暂等待。始终重绑原三端口，不发 INVITE。
        long until = System.nanoTime()+240_000_000L;
        for (int delay=2; !closing.get(); delay=Math.min(delay*2,20)) {
            try {
                return bind(out,generation,saved,base);
            } catch (BindException busy) {
                if (System.nanoTime() >= until) throw busy;
                Thread.sleep(delay);
            }
        }
        throw new InterruptedException("Closing local dialog");
    }

    private static PeerSockets bind(SpeechBackend.Output out, AtomicLong generation,
                                    PeerHandoff.Binding saved, int base) throws IOException {
        var socket = new DatagramSocket(new InetSocketAddress("127.0.0.1",base==0 ? 0 : base+2));
        try {
            return new PeerSockets(socket,new PeerAudio(out,generation,saved,base));
        } catch (IOException | RuntimeException failed) {
            socket.close();
            throw failed;
        }
    }

    @Override public void close() throws IOException {
        try { media.close(); }
        finally { sip.close(); }
    }
}
