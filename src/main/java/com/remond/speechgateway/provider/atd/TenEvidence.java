package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.llm.LanguageModel;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 每通一个文本判轮器。后台线程仅做推理，只有通话循环能接纳标签或改变等待。
 * 取稿与句末复核并行。提交前没有新鲜结果就沿用原决定，不为请求本身等一帧。
 */
final class TenEvidence implements AutoCloseable {
    enum Mode { SHADOW, GUARD }
    private static final long DEADLINE_NS=TimeUnit.MILLISECONDS.toNanos(300);
    private static final long MAX_HOLD_MS=320;
    private static final long QUIET_LIMIT_MS=1600;

    private final Mode mode;
    private final LanguageModel model;
    private final Consumer<Runnable> loop;
    private final BiConsumer<String,Long> trace;
    private final LongSupplier nanos;
    private final ThreadPoolExecutor worker;
    private volatile Job current;
    private volatile boolean closed;
    private long until=-1;
    private boolean decided;

    private static final class Job {
        final long owner,voice,through,started;
        final String text;
        volatile LanguageModel.Call call;
        String label="";
        Job(long owner,long voice,long through,String text,long started) {
            this.owner=owner;
            this.voice=voice;
            this.through=through;
            this.text=text;
            this.started=started;
        }
        boolean matches(long epoch,long speech,String value) {
            return owner==epoch && voice==speech && text.equals(value);
        }
    }

    TenEvidence(Mode mode,LanguageModel model,Consumer<Runnable> loop,
                BiConsumer<String,Long> trace,LongSupplier nanos) {
        this.mode=mode;
        this.model=model;
        this.loop=loop;
        this.trace=trace;
        this.nanos=nanos;
        worker=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1),
                Thread.ofPlatform().name("atd-ten-local").daemon().factory(),
                new ThreadPoolExecutor.DiscardOldestPolicy());
    }

    // 只去掉 ASR 自动补在句末的标点，不截取后半句或改变中间的数字和停顿。
    static String normalize(String text) {
        return text.strip().replaceFirst("[，。、；？！…：;,.?!: ]+$","");
    }

    void observe(long owner,long voice,long through,String text,boolean candidate) {
        if (closed || decided) return;
        if (text.length()>128 || through<voice || text.isBlank()) { revoke(); return; }
        String value=normalize(text);
        if (current!=null && current.matches(owner,voice,value)) return;
        revoke();
        if (!candidate || value.isBlank()) return;
        var job=new Job(owner,voice,through,value,nanos.getAsLong());
        current=job;
        trace.accept("ten_request",through);
        worker.execute(()->infer(job));
    }

    private void infer(Job job) {
        if (closed || current!=job) return;
        StringBuilder output=new StringBuilder();
        try {
            if (nanos.getAsLong()-job.started<DEADLINE_NS) {
                job.call=model.prepare(List.of(Map.of("role","user","content",job.text)));
                if (closed || current!=job) { job.call.cancel(); return; }
                job.call.execute(output::append);
            }
        } catch (IOException | RuntimeException failed) {
            output.setLength(0);
        } finally {
            job.call=null;
        }
        if (!closed && current==job) loop.accept(()->accept(job,output.toString()));
    }

    private void accept(Job job,String label) {
        if (closed || current!=job || decided) return;
        job.label=nanos.getAsLong()-job.started>=DEADLINE_NS ? "late" : switch(label) {
            case "finished","unfinished","wait" -> label;
            default -> "unavailable";
        };
        trace.accept("ten_"+job.label,job.through);
    }

    /** 只在原本已经可以提交的时点调用，额外等待不跨轮、不重置。 */
    boolean hold(long owner,long voice,long through,String confirmed,long input,boolean eligible,boolean rising) {
        if (closed) return false;
        if (until>=0) {
            if (input<until || rising) return true;
            until=-1;
            trace.accept("ten_release",input);
            return false;
        }
        if (decided || !eligible) return false;
        decided=true;
        Job job=current;
        if (job==null || !job.matches(owner,voice,normalize(confirmed)) || job.through>through) {
            trace.accept("ten_no_match",input);
            return false;
        }
        if (job.label.isEmpty()) {
            trace.accept("ten_pending",input);
            return false;
        }
        // 只保护未说完的句子。wait 交给已有的明确等待意图规则，避免把撤销或改口再延迟一拍。
        if (!"unfinished".equals(job.label)) return false;
        long bound=Math.min(input+MAX_HOLD_MS,voice+QUIET_LIMIT_MS);
        if (input>=bound) return false;
        if (mode==Mode.SHADOW) {
            trace.accept("ten_shadow_hold",input);
            return false;
        }
        until=bound;
        trace.accept("ten_hold",input);
        return true;
    }

    Mode mode() { return mode; }
    boolean holding() { return until>=0; }

    private void revoke() {
        Job old=current;
        current=null;
        if (old==null) return;
        var call=old.call;
        if (call!=null) CompletableFuture.runAsync(call::cancel);
    }

    void reset() {
        revoke();
        until=-1;
        decided=false;
    }

    @Override public void close() {
        if (closed) return;
        closed=true;
        revoke();
        worker.shutdownNow();
        model.close();
    }
}
