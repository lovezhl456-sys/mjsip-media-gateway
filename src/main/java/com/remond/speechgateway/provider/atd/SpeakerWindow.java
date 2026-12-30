package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.inference.SpeakerVerifier;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 仅通内对比。参考取自首次通过主控确认的干净来电，不随短段自动漂移。 */
final class SpeakerWindow implements AutoCloseable {
    private final SpeakerVerifier verifier;
    private final Consumer<Runnable> loop;
    private final BiConsumer<String,Long> trace;
    private final byte[] buffer=new byte[32000*4];
    private byte[] reference;
    private int length, voiced;
    private long epoch, checked,clock,otherUntil;
    private boolean collecting,eligible,closed,locked;
    private CompletableFuture<Double> running;

    SpeakerWindow(SpeakerVerifier verifier,Consumer<Runnable> loop,BiConsumer<String,Long> trace) {
        this.verifier=verifier;
        this.loop=loop;
        this.trace=trace;
    }

    synchronized void begin(long id,boolean isolated) {
        cancel();
        length=voiced=0;
        checked=otherUntil=0;
        epoch=id;
        eligible=isolated;
        collecting=!closed && !locked;
    }

    synchronized void frame(byte[] pcm,long end,boolean voicedFrame,boolean echo) {
        clock=end;
        if (!collecting || pcm.length!=640) return;
        if (echo) { eligible=false; return; }
        if (!voicedFrame && voiced==0) return;
        if (length+pcm.length>buffer.length) return;
        System.arraycopy(pcm,0,buffer,length,pcm.length);
        length+=pcm.length;
        if (voicedFrame) voiced+=20;
        if (reference==null || running!=null || !voicedFrame || voiced<800 || voiced-checked<600) return;
        long id=epoch;
        checked=voiced;
        try {
            var pending=verifier.compare(reference,Arrays.copyOf(buffer,length));
            running=pending;
            pending.whenComplete((score,error)->loop.accept(()->accept(id,end,pending,score,error)));
        } catch (RuntimeException unavailable) { trace.accept("speaker_unavailable",end); }
    }

    private synchronized void accept(long id,long end,CompletableFuture<Double> pending,Double score,Throwable error) {
        if (closed || locked || pending!=running || epoch!=id || !collecting) return;
        running=null;
        if (clock-end>360) return;
        otherUntil=0;
        if (error!=null || score==null || !Double.isFinite(score) || Math.abs(score)>1.0001) {
            trace.accept("speaker_unavailable",end);
            return;
        }
        // 保守分区，只给受话人规则附加证据，不否决叫停。阈值需用本机分人样本标定。
        if (score<0.20) otherUntil=end+620;
        trace.accept(score<0.20 ? "speaker_other" : score>=0.55 ? "speaker_match" : "speaker_unknown",end);
    }

    synchronized boolean other(long now) { return collecting && otherUntil>0 && now<=otherUntil; }

    synchronized void finish(long id) {
        if (epoch==id) { collecting=false; cancel(); }
    }

    synchronized void commit(long id,boolean safe) {
        if (closed || epoch!=id || locked || reference!=null || !safe || !eligible || voiced<1600) return;
        reference=Arrays.copyOf(buffer,length);
        trace.accept("speaker_reference",clock);
    }

    synchronized void handoff() {
        locked=true;
        collecting=false;
        erase();
    }

    private void cancel() {
        var previous=running;
        running=null;
        if (previous!=null) previous.cancel(true);
    }

    private void erase() {
        cancel();
        if (reference!=null) Arrays.fill(reference,(byte)0);
        reference=null;
        Arrays.fill(buffer,(byte)0);
    }

    @Override public synchronized void close() {
        closed=true;
        collecting=false;
        erase();
    }
}
