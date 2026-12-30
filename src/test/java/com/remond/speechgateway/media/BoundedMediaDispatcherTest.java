package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class BoundedMediaDispatcherTest {

    @Test
    void continuesAfterCallbackThrowsRuntimeException() throws InterruptedException {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("callback-failure-test", 2);
        AtomicBoolean failingCallbackStarted = new AtomicBoolean();
        CountDownLatch followingCallbackRan = new CountDownLatch(1);

        try {
            dispatcher.dispatch(() -> {
                failingCallbackStarted.set(true);
                throw new IllegalStateException("expected test failure");
            });
            dispatcher.dispatch(followingCallbackRan::countDown);

            assertThat(followingCallbackRan.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(failingCallbackStarted).isTrue();
            assertThat(dispatcher.droppedCallbacks()).isZero();
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void dropsOldestQueuedCallbackWhenBoundedQueueIsFull() throws InterruptedException {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("bounded-queue-test", 2);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch retainedCallbacksRan = new CountDownLatch(2);
        Queue<String> executed = new ConcurrentLinkedQueue<>();

        try {
            // 占住唯一 worker，使后续三个任务确定地竞争两个队列槽位。
            dispatcher.dispatch(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            dispatcher.dispatch(() -> record("oldest", executed, retainedCallbacksRan));
            dispatcher.dispatch(() -> record("middle", executed, retainedCallbacksRan));
            dispatcher.dispatch(() -> record("newest", executed, retainedCallbacksRan));

            assertThat(dispatcher.droppedCallbacks()).isEqualTo(1);
            releaseWorker.countDown();

            assertThat(retainedCallbacksRan.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(executed).containsExactly("middle", "newest");
            assertThat(dispatcher.droppedCallbacks()).isEqualTo(1);
        } finally {
            releaseWorker.countDown();
            dispatcher.close();
        }
    }

    @Test
    void closeDrainsQueuedCallbacksAndRejectsNewCallbacks() throws InterruptedException {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("closed-dispatcher-test", 2);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerStopped = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        AtomicBoolean queuedCallbackRan = new AtomicBoolean();
        CountDownLatch postCloseCallbackRan = new CountDownLatch(1);

        try {
            dispatcher.dispatch(() -> {
                workerStarted.countDown();
                try {
                    neverReleased.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } finally {
                    workerStopped.countDown();
                }
            });
            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            dispatcher.dispatch(() -> queuedCallbackRan.set(true));
            dispatcher.close();
            dispatcher.dispatch(postCloseCallbackRan::countDown);

            assertThat(workerStopped.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(postCloseCallbackRan.await(200, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(queuedCallbackRan).isFalse();
            assertThat(dispatcher.droppedCallbacks()).isEqualTo(2);
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void queuedControlCallbackIsRetainedWhenAudioQueueOverflows() throws InterruptedException {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("control-priority-test", 2);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch retainedCallbacksRan = new CountDownLatch(2);
        Queue<String> executed = new ConcurrentLinkedQueue<>();

        try {
            dispatcher.dispatch(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            dispatcher.dispatchControl(() -> record("dtmf", executed, retainedCallbacksRan));
            dispatcher.dispatch(() -> record("old-audio", executed, retainedCallbacksRan));
            dispatcher.dispatch(() -> record("new-audio", executed, retainedCallbacksRan));

            assertThat(dispatcher.droppedCallbacks()).isEqualTo(1);
            releaseWorker.countDown();

            assertThat(retainedCallbacksRan.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(executed).containsExactly("dtmf", "new-audio");
        } finally {
            releaseWorker.countDown();
            dispatcher.close();
        }
    }

    @Test
    void controlArrivingAfterAudioBacklogExecutesFirst() throws InterruptedException {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("control-order-test", 3);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch retainedCallbacksRan = new CountDownLatch(3);
        Queue<String> executed = new ConcurrentLinkedQueue<>();

        try {
            dispatcher.dispatch(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

            dispatcher.dispatch(() -> record("audio-1", executed, retainedCallbacksRan));
            dispatcher.dispatch(() -> record("audio-2", executed, retainedCallbacksRan));
            dispatcher.dispatchControl(() -> record("dtmf", executed, retainedCallbacksRan));
            releaseWorker.countDown();

            assertThat(retainedCallbacksRan.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(executed).containsExactly("dtmf", "audio-1", "audio-2");
            assertThat(dispatcher.droppedCallbacks()).isZero();
        } finally {
            releaseWorker.countDown();
            dispatcher.close();
        }
    }

    @Test
    void concurrentCloseWaitsForTheWorkerToTerminate() throws Exception {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("concurrent-close-test", 2);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerInterrupted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicBoolean secondCloseReturned = new AtomicBoolean();

        dispatcher.dispatch(() -> {
            workerStarted.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = releaseWorker.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    workerInterrupted.countDown();
                }
            }
        });
        assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

        Thread firstCloser = new Thread(dispatcher::close);
        firstCloser.start();
        assertThat(workerInterrupted.await(2, TimeUnit.SECONDS)).isTrue();

        Thread secondCloser = new Thread(() -> {
            dispatcher.close();
            secondCloseReturned.set(true);
        });
        secondCloser.start();
        try {
            Thread.sleep(100);
            assertThat(secondCloseReturned).isFalse();
        } finally {
            releaseWorker.countDown();
        }

        firstCloser.join(2_000);
        secondCloser.join(2_000);
        assertThat(firstCloser.isAlive()).isFalse();
        assertThat(secondCloser.isAlive()).isFalse();
        assertThat(secondCloseReturned).isTrue();
    }

    @Test
    void workerCloseDoesNotDeadlockWithAnExternalCloseOwner() throws Exception {
        BoundedMediaDispatcher dispatcher = new BoundedMediaDispatcher("worker-reentrant-close-test", 2);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerReentrantCloseReturned = new CountDownLatch(1);
        CountDownLatch waitUntilInterrupted = new CountDownLatch(1);

        dispatcher.dispatch(() -> {
            workerStarted.countDown();
            try {
                waitUntilInterrupted.await();
            } catch (InterruptedException error) {
                dispatcher.close();
                workerReentrantCloseReturned.countDown();
            }
        });
        assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();

        Thread externalCloser = new Thread(dispatcher::close);
        // 若回归成死锁，失败的测试也不能用非 daemon 线程挂住整个 Surefire JVM。
        externalCloser.setDaemon(true);
        externalCloser.start();

        assertThat(workerReentrantCloseReturned.await(2, TimeUnit.SECONDS)).isTrue();
        externalCloser.join(2_000);
        assertThat(externalCloser.isAlive()).isFalse();
        dispatcher.close();
    }

    @Test
    void dispatchesSipAnswerOnceEvenWhenTheControlQueueIsFull() throws Exception {
        var dispatcher = new BoundedMediaDispatcher("sip-answer-test", 1);
        var entered = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var delivered = new CountDownLatch(2);
        var results = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        dispatcher.dispatch(() -> {
            entered.countDown();
            try {
                unblock.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            dispatcher.dispatchControl(() -> record("old", results, delivered));
            dispatcher.dispatchSipAnswer(() -> record("answer", results, delivered));
            dispatcher.dispatchControl(() -> record("new", results, delivered));
            dispatcher.dispatchSipAnswer(() -> record("duplicate", results, delivered));
            unblock.countDown();
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(results).containsExactly("answer", "new");
        } finally {
            unblock.countDown();
            dispatcher.close();
        }
    }

    private static void record(String value, Queue<String> executed, CountDownLatch latch) {
        executed.add(value);
        latch.countDown();
    }
}
