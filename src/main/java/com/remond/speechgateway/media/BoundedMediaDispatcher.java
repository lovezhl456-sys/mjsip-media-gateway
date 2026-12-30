package com.remond.speechgateway.media;

import com.remond.speechgateway.support.CloseCompletion;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 将业务 SDK/WebSocket 回调隔离出 Media Core 实时调度线程。 */
final class BoundedMediaDispatcher implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(BoundedMediaDispatcher.class);

    private final LongAdder dropped = new LongAdder();
    private final LongConsumer dropRecorder;
    private final Object lifecycleLock = new Object();
    private final int capacity;
    private final Deque<CallbackTask> controlQueue = new ArrayDeque<>();
    private final Deque<CallbackTask> audioQueue = new ArrayDeque<>();
    private final Thread workerThread;
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private final CloseCompletion closeCompletion = new CloseCompletion();
    private boolean closed;
    private boolean answerAccepted;
    private CallbackTask sipAnswer;

    BoundedMediaDispatcher(String threadName, int capacity) {
        this(threadName, capacity, ignored -> { });
    }

    BoundedMediaDispatcher(String threadName, int capacity, LongConsumer dropRecorder) {
        if (capacity < 1) {
            throw new IllegalArgumentException("callback queue capacity 必须大于 0");
        }
        this.capacity = capacity;
        this.dropRecorder = Objects.requireNonNull(dropRecorder, "dropRecorder");
        this.workerThread = new Thread(this::runMailbox, threadName);
        this.workerThread.setDaemon(true);
        this.workerThread.start();
    }

    void dispatch(Runnable callback) {
        enqueue(callback, false);
    }

    void dispatchControl(Runnable callback) {
        enqueue(callback, true);
    }

    void dispatchSipAnswer(Runnable callback) {
        synchronized (lifecycleLock) {
            if (!closed && !answerAccepted) {
                answerAccepted = true;
                sipAnswer = new CallbackTask(callback, true);
                lifecycleLock.notifyAll();
            }
        }
    }

    private void enqueue(Runnable callback, boolean control) {
        Objects.requireNonNull(callback, "callback");
        synchronized (lifecycleLock) {
            if (closed) {
                recordDropped(1);
                return;
            }
            CallbackTask task = new CallbackTask(callback, control);
            if (queuedSize() >= capacity && !makeRoomFor(task)) {
                recordDropped(1);
                return;
            }
            if (control) {
                controlQueue.addLast(task);
            } else {
                audioQueue.addLast(task);
            }
            lifecycleLock.notifyAll();
        }
    }

    long droppedCallbacks() {
        return dropped.sum();
    }

    @Override
    public void close() {
        if (!closeCompletion.tryBegin()) {
            // 外部线程可能正 join worker；worker 若反过来等待 close owner 会形成永久环路。
            if (Thread.currentThread() == workerThread) {
                return;
            }
            closeCompletion.awaitUnlessOwner();
            return;
        }

        boolean workerOwnsClose = Thread.currentThread() == workerThread;
        Throwable failure = null;
        try {
            stopAccepting();
            if (!workerOwnsClose) {
                awaitWorkerTermination();
            }
        } catch (RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            // worker 在自己的 callback 中触发 close 时不能 join 自己；由 runMailbox finally 完成屏障。
            if (!workerOwnsClose || failure != null) {
                closeCompletion.complete(failure);
            }
        }
    }

    void stopAccepting() {
        synchronized (lifecycleLock) {
            if (!closed) {
                closed = true;
                recordDropped(queuedSize());
                sipAnswer = null;
                controlQueue.clear();
                audioQueue.clear();
                workerThread.interrupt();
                lifecycleLock.notifyAll();
            }
        }
    }

    CompletionStage<Void> stopped() {
        return stopped.minimalCompletionStage();
    }

    private void awaitWorkerTermination() {
        if (Thread.currentThread() == workerThread) {
            return;
        }
        boolean interrupted = false;
        while (workerThread.isAlive()) {
            try {
                workerThread.join();
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void completeWorkerOwnedClose() {
        if (closeCompletion.isOwnerThread()) {
            closeCompletion.complete(null);
        }
    }

    private CallbackTask takeNext() {
        synchronized (lifecycleLock) {
            while (!closed && sipAnswer == null && controlQueue.isEmpty() && audioQueue.isEmpty()) {
                try {
                    lifecycleLock.wait();
                } catch (InterruptedException error) {
                    if (closed) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
            if (closed) {
                return null;
            }
            if (sipAnswer != null) {
                CallbackTask answer = sipAnswer;
                sipAnswer = null;
                return answer;
            }
            return controlQueue.isEmpty() ? audioQueue.removeFirst() : controlQueue.removeFirst();
        }
    }

    private boolean makeRoomFor(CallbackTask incoming) {
        if (!audioQueue.isEmpty()) {
            audioQueue.removeFirst();
            recordDropped(1);
            return true;
        }
        if (incoming.control() && !controlQueue.isEmpty()) {
            controlQueue.removeFirst();
            recordDropped(1);
            return true;
        }
        return false;
    }

    private int queuedSize() {
        return controlQueue.size() + audioQueue.size();
    }

    private void runMailbox() {
        try {
            while (true) {
                CallbackTask task = takeNext();
                if (task == null) {
                    return;
                }
                task.run();
            }
        } finally {
            completeWorkerOwnedClose();
            stopped.complete(null);
        }
    }

    private void recordDropped(long count) {
        if (count <= 0) {
            return;
        }
        dropped.add(count);
        try {
            dropRecorder.accept(count);
        } catch (RuntimeException error) {
            LOGGER.warn("媒体回调丢弃指标记录失败", error);
        }
    }

    private record CallbackTask(Runnable callback, boolean control) implements Runnable {

        private CallbackTask {
            Objects.requireNonNull(callback, "callback");
        }

        @Override
        public void run() {
            try {
                callback.run();
            } catch (RuntimeException error) {
                LOGGER.warn("媒体业务回调失败，实时媒体线程继续运行", error);
            }
        }
    }
}
