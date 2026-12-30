package com.remond.speechgateway.provider.atd;

import java.io.IOException;
import java.nio.channels.Selector;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 仅在句末与新起音同拍时安排断流兜底。不把通话时钟交给巡检线程，也不忙等。
 * 每通只保留一个等待者。它只能投递回调，实际关轮仍由通话事件线程裁决。
 */
final class OnsetTimer implements AutoCloseable {
    private final ScheduledExecutorService fallback;
    private ScheduledFuture<?> recovery;
    private volatile Thread pending;
    private boolean closed;

    OnsetTimer(ScheduledExecutorService fallback) { this.fallback=fallback; }

    synchronized void after(long delayMs,Runnable post) {
        if (closed) return;
        cancel();
        long due=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(delayMs);
        pending=new Thread(()->await(due,post),"mjsip-atd-onset");
        pending.setDaemon(true);
        pending.start();
    }

    private void await(long due,Runnable post) {
        Thread owner=Thread.currentThread();
        try (var timer=Selector.open()) {
            while (pending==owner && !owner.isInterrupted()) {
                long remaining=due-System.nanoTime();
                if (remaining<=0) break;
                // select(0) 会无限等待。提前醒来时重新核对同一个绝对时刻。
                timer.select(Math.ceilDiv(remaining,1_000_000L));
            }
        } catch (IOException | UnsupportedOperationException error) {
            synchronized (this) {
                if (owner==pending)
                    recovery=fallback.schedule(()->fire(owner,post),Math.max(0,due-System.nanoTime()),TimeUnit.NANOSECONDS);
            }
            return;
        }
        fire(owner,post);
    }

    private void fire(Thread owner,Runnable post) {
        synchronized (this) {
            if (owner!=pending) return;
            pending=null;
            recovery=null;
        }
        post.run();
    }

    synchronized void cancel() {
        if (pending!=null) pending.interrupt();
        if (recovery!=null) recovery.cancel(false);
        pending=null;
        recovery=null;
    }

    @Override public synchronized void close() {
        closed=true;
        cancel();
    }
}
