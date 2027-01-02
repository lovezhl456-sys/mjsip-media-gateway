package com.remond.speechgateway.service;

import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.StreamingInputProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Counter;
import com.remond.speechgateway.diagnostics.signal.CallTrace;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每个旁路各自串行。实时线程只进队，不进入第三方回调。 */
final class InputObservers {
    static final int CAPACITY = 16;
    private static final Logger LOG = LoggerFactory.getLogger(InputObservers.class);
    private final String session;
    private final String ref = UUID.randomUUID().toString();
    private final List<Lane> lanes;
    private final MeterRegistry meters;
    private final Counter overflow;
    private final Counter cancelled;
    private final Counter closed;
    private volatile CallTrace.Leg trace = CallTrace.Leg.OFF;
    private final CompletableFuture<Void> finished;

    InputObservers(String id, List<StreamingInputProvider> providers, MeterRegistry meters) {
        this.session = id;
        this.meters = meters;
        overflow = meters.counter("speech.gateway.observer.dropped", "reason", "overflow");
        cancelled = meters.counter("speech.gateway.observer.dropped", "reason", "cancelled");
        closed = meters.counter("speech.gateway.observer.dropped", "reason", "closed");
        lanes = providers.stream().map(Lane::new).toList();
        finished = CompletableFuture.allOf(lanes.stream().map(l -> l.done).toArray(CompletableFuture<?>[]::new));
    }

    void open(int rate) {
        int attempted = 0;
        try {
            for (var lane : lanes) {
                attempted++;
                lane.provider.open(session, rate);
            }
            for (var lane : lanes) lane.worker.start();
        } catch (RuntimeException | Error failure) {
            for (int i = attempted - 1; i >= 0; i--) {
                var lane = lanes.get(i);
                try {
                    if (lane.worker.getState() == Thread.State.NEW) lane.provider.close(session);
                    else lane.stop();
                } catch (RuntimeException | Error cleanup) {
                    if (failure != cleanup) failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    void observe(CallTrace.Leg leg) { trace = leg; }

    void audio(long generation, PcmPacket packet) {
        var audio = new Audio(generation, packet);
        for (var lane : lanes) lane.offer(audio);
    }

    void cut(long generation, String reason, boolean discardInput) {
        for (var lane : lanes) lane.cut(new Change(generation, reason), discardInput);
    }

    void discard() {
        for (var lane : lanes) lane.discard();
    }

    void close(Runnable released) {
        lanes.reversed().forEach(Lane::stop);
        // 不合作的 SDK 不能永久占住清理线程，也不能在完成前让同名会话覆盖它。
        var cleanup = finished.thenRun(released);
        try {
            cleanup.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            meters.counter("speech.gateway.observer.failures", "stage", "timeout").increment();
            LOG.warn("observer={} stage=close state=pending", ref);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("observer={} stage=close state=interrupted", ref);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("旁路释放失败", failure.getCause());
        }
    }

    private sealed interface Item permits Audio, Change {}
    private record Audio(long generation, PcmPacket packet) implements Item {}
    private record Change(long generation, String reason) implements Item {}

    private final class Lane {
        final StreamingInputProvider provider;
        final Thread worker;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        final ArrayDeque<Item> pending = new ArrayDeque<>();
        private int frames;
        private long generation;
        private boolean closing;
        private long failures;

        Lane(StreamingInputProvider provider) {
            this.provider = provider;
            worker = Thread.ofVirtual().name("gateway-input-observer").unstarted(this::run);
        }

        synchronized void offer(Audio audio) {
            if (closing || audio.generation < generation) return;
            if (frames == CAPACITY) {
                // 保留代次边界，优先淘汰最旧语音。相邻控制通知只需保留最新代次。
                var first = pending.peek() instanceof Change ? pending.remove() : null;
                pending.remove();
                if (first != null && !(pending.peek() instanceof Change)) pending.addFirst(first);
                frames--;
                overflow.increment();
            }
            frames++;
            pending.add(audio);
            LockSupport.unpark(worker);
        }

        synchronized void cut(Change change, boolean discardInput) {
            if (closing || change.generation < generation) return;
            generation = change.generation;
            if (discardInput) discard();
            if (pending.peekLast() instanceof Change) pending.removeLast();
            pending.add(change);
            LockSupport.unpark(worker);
        }

        synchronized void discard() {
            if (frames == 0) return;
            cancelled.increment(frames);
            var latest = pending.stream().filter(Change.class::isInstance).reduce((a, b) -> b);
            pending.clear();
            latest.ifPresent(pending::add);
            frames = 0;
        }

        synchronized void stop() {
            if (closing) return;
            closing = true;
            if (frames > 0) closed.increment(frames);
            pending.clear();
            worker.interrupt();
        }

        private void failed(String stage, long number, RuntimeException error) {
            meters.counter("speech.gateway.observer.failures", "stage", stage).increment();
            // 一帧一次的异常只记录第一条和后续 2 的幂次，避免输出 SDK 原文或把日志写满。
            if ((++failures & (failures - 1)) == 0 || stage.equals("close")) {
                LOG.warn("observer={} root={} leg={} generation={} provider={} stage={} failure={} count={}",
                        ref, trace.rootId(), trace.name(), number, provider.getClass().getName(),
                        stage, error.getClass().getSimpleName(), failures);
                trace.event("observer", "observer_failed", ref, java.util.Map.of(
                        "stage", stage, "generation", number, "count", failures));
            }
        }

        private void run() {
            try {
                while (true) {
                    Item item;
                    synchronized (this) {
                        if (closing) break;
                        item = pending.poll();
                        if (item instanceof Audio) frames--;
                    }
                    if (item == null) {
                        LockSupport.park();
                        Thread.interrupted();
                        continue;
                    }
                    try {
                        if (item instanceof Audio audio) provider.accept(session, audio.generation, audio.packet);
                        else if (item instanceof Change change) provider.interrupt(session, change.generation, change.reason);
                    } catch (RuntimeException error) {
                        if (item instanceof Audio audio) failed("audio", audio.generation, error);
                        else if (item instanceof Change change) failed("interrupt", change.generation, error);
                    }
                }
            } finally {
                Thread.interrupted();
                try { provider.close(session); }
                catch (RuntimeException error) { failed("close", generation, error); }
                finally { done.complete(null); }
            }
        }
    }
}
