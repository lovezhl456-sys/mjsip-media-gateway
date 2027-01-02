package com.remond.speechgateway.service;

import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.diagnostics.signal.CallTrace;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** 只在本腿控制锁内操作。媒体写回仅推进已发帧游标，不反向获取控制锁。 */
final class PromptPlayback {
    final String id, clip;
    private final byte[] pcm;
    private final CallTrace.Leg trace;
    private AtomicInteger cursor=new AtomicInteger();
    private int queued;
    private long progress=System.nanoTime();
    private int previous;
    boolean paused;

    PromptPlayback(String id,String clip,byte[] pcm,CallTrace.Leg trace) {
        this.id=id; this.clip=clip; this.pcm=pcm; this.trace=trace;
    }
    int positionMs() { return cursor.get()*20; }

    void mark(String state,long gen) {
        trace.event("play",state,id,Map.of("clip",clip,"positionMs",positionMs(),"generation",gen));
    }
    void pause(boolean value,long gen) {
        paused=value;
        // 旧回执持有原游标，即使晚到也不能推进新的播放。
        cursor=new AtomicInteger(cursor.get());
        previous=queued=cursor.get();
        progress=System.nanoTime();
        mark(value?"paused":"continued",gen);
    }
    String pump(MediaSessionPort media,long gen) {
        if (paused) return null;
        var sent=cursor;
        int current=sent.get();
        if (current*320==pcm.length) return "completed";
        if (current!=previous) { previous=current; progress=System.nanoTime(); }
        if (System.nanoTime()-progress>2_000_000_000L) return "tx_timeout";
        // 回执来自最终发送时钟。让慢一拍的控制线程能提前供帧，暂停仍只从已发位置续播。
        int limit = current + Math.clamp(media.promptWindowFrames(), 1, 6);
        while (queued<limit && queued*320<pcm.length) {
            int offset=queued*320;
            if (!media.offerPcm(gen,Arrays.copyOfRange(pcm,offset,offset+320),()->{
                if (sent.incrementAndGet()==1) trace.event("play","first_tx",id,Map.of("generation",gen));
            })) break;
            queued++;
        }
        return null;
    }
}
