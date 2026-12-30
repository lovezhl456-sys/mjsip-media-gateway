package com.remond.speechgateway.sip;

import com.remond.speechgateway.media.local.LocalDownlink;
import com.remond.speechgateway.provider.SpeechBackend;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** 只复用已有的内线下行，不发送上行、不创建第二通 SIP 或推理会话。 */
final class StandbyAudio implements AutoCloseable, Runnable {
    static final long RETRY_NANOS = 200_000_000L;
    private final int remote;
    private final Supplier<LocalDownlink.Receiver> connect;
    private final SpeechBackend.Output output;
    private final AtomicLong generation;
    private final PeerDownlink downlink = new PeerDownlink();
    private final ByteBuffer receive = ByteBuffer.allocate(172);
    private LocalDownlink.Receiver local;
    private long nextTry;
    private boolean attempted, finished;

    StandbyAudio(String id, PeerHandoff.Binding first, SpeechBackend.Output output, AtomicLong generation) {
        this(first.remote(), () -> LocalDownlink.listen(id,first.remote(),first.rtp(),null),output,generation);
    }

    StandbyAudio(int remote, Supplier<LocalDownlink.Receiver> connect, SpeechBackend.Output output, AtomicLong generation) {
        this.remote=remote;
        this.connect=connect;
        this.output=output;
        this.generation=generation;
    }

    @Override public void run() { pump(System.nanoTime()); }

    void pump(long now) {
        // 只在持有该对话的端口租约期间重连。首次绑定稍迟或读端被丢弃时，保留之前的去重进度。
        if (finished) return;
        if (local == null || !local.isOpen()) {
            if (attempted && now-nextTry<0) return;
            attempted=true;
            nextTry=now+RETRY_NANOS;
            local=connect.get();
            if (local==null) return;
        }
        long current = generation.get();
        for (int i=0; i<8; i++) {
            receive.clear();
            int count = local.read(receive);
            if (count == 0) break;
            byte[] pcm = downlink.decode(receive.flip(),count,remote,true,true);
            // 保持、转人工和旧代次沿用 GatewaySession 中的同一检查。
            if (pcm != null) output.play(current,pcm,8000);
        }
    }

    LocalDownlink.Receiver transfer(PeerDownlink next) {
        finished = true;
        var link = local;
        local = null;
        next.merge(downlink);
        return link != null && link.isOpen() ? link : null;
    }

    @Override public void close() {
        finished = true;
        if (local != null) local.close();
        local = null;
    }
}
