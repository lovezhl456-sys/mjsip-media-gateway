package com.remond.speechgateway.support;

import java.util.Objects;

/** 执行全部资源清理动作，并在最后保留首个异常及其 suppressed 异常。 */
public final class CleanupAccumulator {

    private Throwable failure;

    public void attempt(Runnable cleanup) {
        Objects.requireNonNull(cleanup, "cleanup");
        try {
            cleanup.run();
        } catch (RuntimeException | Error error) {
            if (failure == null) {
                failure = error;
            } else if (failure != error) {
                failure.addSuppressed(error);
            }
        }
    }

    public void rethrowIfFailed() {
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }
}
