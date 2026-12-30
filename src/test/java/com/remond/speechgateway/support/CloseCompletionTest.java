package com.remond.speechgateway.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CloseCompletionTest {

    @Test
    void concurrentCloserWaitsAndObservesTheSameFailure() throws Exception {
        CloseCompletion completion = new CloseCompletion();
        IllegalStateException failure = new IllegalStateException("close failed");
        assertThat(completion.tryBegin()).isTrue();

        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicBoolean waiterReturned = new AtomicBoolean();
        AtomicReference<Throwable> observed = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            waiterStarted.countDown();
            try {
                completion.awaitUnlessOwner();
            } catch (RuntimeException | Error error) {
                observed.set(error);
            } finally {
                waiterReturned.set(true);
            }
        });
        waiter.start();

        assertThat(waiterStarted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(waiterReturned).isFalse();
        completion.complete(failure);
        waiter.join(1_000);

        assertThat(waiterReturned).isTrue();
        assertThat(observed.get()).isSameAs(failure);
        assertThat(completion.tryBegin()).isFalse();
        assertThatThrownBy(completion::awaitUnlessOwner).isSameAs(failure);
    }
}
