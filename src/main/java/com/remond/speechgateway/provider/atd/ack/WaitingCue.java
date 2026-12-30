package com.remond.speechgateway.provider.atd.ack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.phrase.LocalPhraseSelector;
import com.remond.speechgateway.llm.phrase.PhraseSelector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 每通电话一个可取消的等待提示。只在正式提交后运行，选择超时或素材缺失时静默跳过。
 * 至多一次实际放音，所有播放和会话权限仍归通话事件线程。
 */
public final class WaitingCue implements AutoCloseable {
    // 以近端连续静音为准。给流式正文留出渲染空间，不能把一句慢提示排进每次普通回答之前。
    private static final long LEAD_MS=420;
    private final CueTiming timing;

    public int afterMs(){return timing.afterMs();}
    public static int defaultAfterMs(){return CueTiming.DEFAULT_MS;}
    public static boolean managed(){return System.getenv(CueTiming.MANAGED_FILE)!=null;}
    private final PhraseSelector selector;
    private final CueLibrary library;
    private final ScheduledThreadPoolExecutor worker;
    private final Consumer<Runnable> dispatch;
    private volatile Pending pending;
    private boolean used, closed;

    private static final class Pending {
        final long due;
        final Consumer<Skip> skipped;
        volatile ScheduledFuture<?> work;
        volatile Runnable delivery;
        Pending(long due, Consumer<Skip> skipped) { this.due=due; this.skipped=skipped; }
    }

    public static Optional<WaitingCue> local(String folder,ObjectMapper json,Consumer<Runnable> dispatch) {
        if (folder==null || folder.isBlank()) return Optional.empty();
        try {
            var directory=Path.of(folder);
            var file=directory.resolve("local.key");
            if (!directory.isAbsolute() || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>66) return Optional.empty();
            var timing=CueTiming.load(System.getenv());
            var bank=new CueLibrary(directory);
            return Optional.of(new WaitingCue(new LocalPhraseSelector(json,Files.readString(file).strip()),bank,dispatch,timing));
        } catch (IOException | RuntimeException e) { return Optional.empty(); }
    }

    WaitingCue(PhraseSelector selector,CueLibrary library,Consumer<Runnable> dispatch,CueTiming timing) {
        this.timing=timing;
        this.selector=selector;
        this.library=library;
        this.dispatch=dispatch;
        worker=new ScheduledThreadPoolExecutor(1, task -> {
            var t=new Thread(task,"atd-local-cue");
            t.setDaemon(true);
            return t;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public enum Skip { NO_CHOICE, UNAVAILABLE, LATE }

    @FunctionalInterface public interface Playback { boolean offer(byte[] clip); }

    public void arm(String question,long quietMs,Playback playback) {
        schedule(question,timing.delay(quietMs),playback);
    }

    public boolean arm(String question,long quietMs,Playback playback,Consumer<Skip> skipped) {
        return schedule(question,timing.delay(quietMs),playback,skipped);
    }

    void schedule(String question,long waitMs,Playback playback) {
        schedule(question,waitMs,playback,ignored->{});
    }

    synchronized boolean schedule(String question,long waitMs,Playback playback,Consumer<Skip> skipped) {
        if (closed || used || pending!=null) return false;
        var p=new Pending(System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(waitMs),skipped);
        pending=p;
        p.work=worker.schedule(()->select(p,question,playback),Math.max(0,waitMs-LEAD_MS),TimeUnit.MILLISECONDS);
        return true;
    }

    private void select(Pending p,String question,Playback playback) {
        if (pending!=p) return;
        byte[] pcm=null;
        Skip missing=Skip.NO_CHOICE;
        try {
            var options=CueLibrary.options(question);
            pcm=selector.select(question,options).filter(options::contains).map(library::lookup).orElse(null);
        } catch (RuntimeException | IOException unavailable) { missing=Skip.UNAVAILABLE; }
        byte[] selected=pcm;
        Skip cause=missing;
        synchronized (this) {
            if (pending!=p) return;
            long remaining=Math.max(0,p.due-System.nanoTime());
            Runnable offer=()->deliver(p,selected,playback,cause);
            p.delivery=offer;
            p.work=worker.schedule(()->dispatch.accept(offer),remaining,TimeUnit.NANOSECONDS);
        }
    }

    // 只在电话事件线程调用。定时器可能晚于上行帧被唤醒，先到的一方消费同一份已选短语。
    // 不提前播放；正文先到、重新开口和超时仍用同一条取消路径。
    public void tick() {
        Pending p=pending;
        if (p==null || System.nanoTime()<p.due) return;
        Runnable offer=p.delivery;
        if (offer!=null) offer.run();
    }

    private void deliver(Pending p,byte[] pcm,Playback playback,Skip missing) {
        if (pending!=p) return;
        pending=null;
        if (pcm==null) p.skipped.accept(missing);
        else if (System.nanoTime()-p.due>TimeUnit.MILLISECONDS.toNanos(120)) p.skipped.accept(Skip.LATE);
        else used=playback.offer(pcm);
    }

    public synchronized boolean cancel() {
        Pending p=pending;
        pending=null;
        if (p!=null) {
            p.work.cancel(false);
            selector.cancel();
        }
        return p!=null;
    }

    @Override public synchronized void close() {
        closed=true;
        cancel();
        worker.shutdownNow();
        selector.close();
    }
}
