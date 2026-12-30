package com.remond.speechgateway.provider.atd.inference;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** 模型仅接收当前音频窗口或一段获准在本机合成的文本，不持有对话。 */
public interface AcousticInference extends AutoCloseable {
    void check() throws IOException;
    String recognize(byte[] pcm, boolean brief) throws IOException;
    byte[] synthesize(String text, String language, double speed) throws IOException;
    @Override void close();

    /** 每项任务独享取消信号。仅在工作线程绑定它，既有实现无需识别调度器。 */
    final class Cancellation {
        private static final ThreadLocal<Cancellation> CURRENT = new ThreadLocal<>();
        private static final Runnable CANCELLED = () -> {};
        private final AtomicReference<Runnable> request = new AtomicReference<>();

        public void run(Runnable action) {
            Cancellation previous = CURRENT.get();
            CURRENT.set(this);
            try {
                action.run();
            } finally {
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        }

        public void cancel() {
            Runnable abort = request.getAndSet(CANCELLED);
            // 只捕获该次请求的句柄。网络关闭可能阻塞，不在通话事件循环中执行。
            if (abort != null && abort != CANCELLED) CompletableFuture.runAsync(abort);
        }

        static Cancellation attach(Runnable abort) throws InterruptedIOException {
            Cancellation owner = CURRENT.get();
            if (owner != null && !owner.request.compareAndSet(null, abort))
                throw new InterruptedIOException("本次推理已撤销");
            return owner;
        }

        void detach(Runnable abort) { request.compareAndSet(abort, null); }
    }
}
