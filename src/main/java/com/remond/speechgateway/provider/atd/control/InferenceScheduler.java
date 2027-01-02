package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.inference.AcousticInference.Cancellation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 等待队列归本通事件循环独占。设备线程只执行单个推理，短段 CPU 推理另走独立通道。 */
final class InferenceScheduler implements AutoCloseable {
    enum Stage { FINAL, FIRST, CONTINUE, PARTIAL, PREVIEW }
    static final class Ticket {
        private final Cancellation cancellation = new Cancellation();
        private Stage stage;
        private volatile boolean discarded;
        private final Runnable action;
        Ticket(Stage stage, Runnable action) { this.stage=stage; this.action=action; }
        void promote() { if (stage==Stage.PREVIEW) stage=Stage.FIRST; }
        void prioritizeFinal() { stage=Stage.FINAL; }
        void cancel() { discarded=true; cancellation.cancel(); }
        private void execute() { cancellation.run(action); }
    }

    private final ArrayList<Ticket> waiting = new ArrayList<>();
    private final ExecutorService device=worker("speech-inference");
    private final ExecutorService cpu=worker("short-inference");
    private final Consumer<Runnable> dispatch;
    private final AtdTrace trace;
    private volatile Ticket running;
    // 主稿判别、同音校验和尺寸复核有各自的取消方。单个 CPU 工作线程不代表只有一份待回调结果。
    private final Set<Cancellation> shortChecks=ConcurrentHashMap.newKeySet();
    private int bypass;
    private volatile boolean closed;

    InferenceScheduler(Consumer<Runnable> dispatch) { this(dispatch,AtdTrace.OFF); }

    InferenceScheduler(Consumer<Runnable> dispatch,AtdTrace trace) {
        this.dispatch=dispatch;
        this.trace=trace;
    }

    static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread=new Thread(r,"mjsip-"+name);
            thread.setDaemon(true);
            return thread;
        });
    }

    <T> Ticket schedule(Stage stage, Callable<T> job, BiConsumer<T,Throwable> complete) {
        waiting.removeIf(t->t.discarded);
        if (closed || waiting.size()>=8) throw new RejectedExecutionException("本通推理队列已满");
        var ticket = new Ticket(stage, ()->run(job,complete,true));
        waiting.add(ticket);
        next();
        return ticket;
    }

    // 与任务共用原来的队列、优先级、取消和回调。run_us 含整次本地推理调用，不等于设备执行时间。
    <T> Ticket schedule(Stage stage,long turn,long position,Callable<T> job,BiConsumer<T,Throwable> complete) {
        if (!trace.enabled()) return schedule(stage,job,complete);
        var clock=new Clock();
        return schedule(stage,()->{
            clock.start=System.nanoTime();
            try { return job.call(); }
            finally { clock.end=System.nanoTime(); }
        },(value,error)->{
            long now=System.nanoTime();
            boolean asr=stage==Stage.FINAL || stage==Stage.PARTIAL;
            trace.event(asr?"asr_timing":"tts_timing",turn,position,"",Map.of(
                    "phase",stage.name().toLowerCase(Locale.ROOT),"ok",error==null,
                    "queue_us",(clock.start-clock.queued)/1000,"run_us",(clock.end-clock.start)/1000,
                    "return_us",(now-clock.end)/1000,"total_us",(now-clock.queued)/1000));
            complete.accept(value,error);
        });
    }

    private static final class Clock {
        final long queued=System.nanoTime();
        long start,end;
    }

    // 每个识别窗口只保留一个在途的短段请求。
    <T> void brief(Callable<T> job, BiConsumer<T,Throwable> complete) {
        cpu.execute(()->run(job,complete,false));
    }

    // 可选复核的预算包含排队时间。超时独立于短识别线程，只有通话事件循环能发布结果。
    <T> Runnable brief(long timeoutMs,Callable<T> job,Consumer<T> done) {
        if (closed) throw new RejectedExecutionException("本通推理已结束");
        var cancel=new Cancellation();
        var result=new CompletableFuture<T>();
        shortChecks.add(cancel);
        try {
            cpu.execute(()->{
                if (!closed && !result.isDone()) cancel.run(()->{
                    try { result.complete(job.call()); }
                    catch (Exception unavailable) { result.complete(null); }
                });
            });
        } catch (RejectedExecutionException rejected) {
            shortChecks.remove(cancel);
            throw rejected;
        }
        result.completeOnTimeout(null,timeoutMs,TimeUnit.MILLISECONDS).thenAccept(value->{
            if (value==null) cancel.cancel();
            if (closed) {
                shortChecks.remove(cancel);
                return;
            }
            dispatch.accept(()->{
                if (shortChecks.remove(cancel) && !closed) done.accept(value);
            });
        });
        return ()->{
            shortChecks.remove(cancel);
            result.cancel(false);
            cancel.cancel();
        };
    }

    private <T> void run(Callable<T> job, BiConsumer<T,Throwable> done, boolean metal) {
        T result;
        try { result=job.call(); }
        catch (Exception e) { finish(null,e,done,metal); return; }
        finish(result,null,done,metal);
    }

    private <T> void finish(T result, Throwable error, BiConsumer<T,Throwable> done, boolean metal) {
        dispatch.accept(()-> {
            if (closed) return;
            if (!metal) { done.accept(result,error); return; }
            try {
                if (!running.discarded) done.accept(result,error);
            } finally {
                running=null;
                next();
            }
        });
    }

    private void next() {
        if (closed || running!=null) return;
        waiting.removeIf(t->t.discarded);
        if (waiting.isEmpty()) { bypass=0; return; }
        var first=waiting.stream().filter(t->t.stage!=Stage.PREVIEW).findFirst().orElse(waiting.get(0));
        var best=waiting.stream().min(Comparator.comparing(t->t.stage)).orElseThrow();
        if (bypass>=2 && best.stage!=Stage.FINAL) best=first;
        bypass=best==first ? 0 : bypass+1;
        waiting.remove(best);
        running=best;
        device.execute(best::execute);
    }

    @Override public void close() {
        closed=true;
        Ticket active=running;
        var cleanup = new CleanupAccumulator();
        if (active != null) cleanup.attempt(active::cancel);
        shortChecks.forEach(check -> cleanup.attempt(check::cancel));
        shortChecks.clear();
        cleanup.attempt(device::shutdownNow);
        cleanup.attempt(cpu::shutdownNow);
        cleanup.rethrowIfFailed();
    }
}
