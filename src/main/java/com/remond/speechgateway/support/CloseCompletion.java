package com.remond.speechgateway.support;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** 协调幂等关闭：一个线程执行清理，其他关闭调用等待并观察同一结果。 */
public final class CloseCompletion {

    private final AtomicBoolean started = new AtomicBoolean();
    private final CountDownLatch completed = new CountDownLatch(1);
    private volatile Thread owner;
    private volatile Throwable failure;

    public boolean tryBegin() {
        if (started.compareAndSet(false, true)) {
            owner = Thread.currentThread();
            return true;
        }
        return false;
    }

    public boolean hasStarted() {
        return started.get();
    }

    public boolean isOwnerThread() {
        return owner == Thread.currentThread();
    }

    public void awaitUnlessOwner() {
        if (owner == Thread.currentThread()) {
            return;
        }
        boolean interrupted = false;
        while (true) {
            try {
                completed.await();
                break;
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        rethrow(failure);
    }

    public void complete(Throwable closeFailure) {
        failure = closeFailure;
        owner = null;
        completed.countDown();
    }

    private static void rethrow(Throwable error) {
        if (error instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (error instanceof Error fatalError) {
            throw fatalError;
        }
    }
}
