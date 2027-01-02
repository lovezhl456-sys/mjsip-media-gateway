package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.store.ModelProfile;
import com.remond.speechgateway.provider.atd.store.Reservation;
import com.remond.speechgateway.provider.atd.store.StoreException;
import com.remond.speechgateway.provider.atd.store.Usage;
import com.remond.speechgateway.provider.atd.store.VoiceStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/** 按通话管理模型使用权。配置、预占和清算都在文字线程完成，不让媒体队列等数据库。 */
final class MeteredModel implements AutoCloseable {
    interface Reply {
        void delta(String text);
        void finish(LanguageModel.Finish reason);
        void failed(String reason);
    }
    static final class Request {
        private volatile boolean cancelled;
        private volatile boolean receivedText;
        private volatile LanguageModel.Call call;
        private boolean handedOff;

        boolean awaitingText() { return !cancelled && !receivedText; }

        // 锁仅保护是否已进入发送阶段，不跨网络读写。
        synchronized boolean begin() {
            if (cancelled) return false;
            handedOff=true;
            return true;
        }

        boolean cancel() {
            boolean sent;
            synchronized (this) {
                cancelled=true;
                sent=handedOff;
            }
            var current=call;
            if (current!=null) current.cancel();
            return sent;
        }
    }

    private final VoiceStore store;
    private final Function<ModelProfile,LanguageModel> factory;
    private final Consumer<Runnable> dispatch;
    private final VoiceEvents events;
    private final AtdTrace trace;
    private final String callId=UUID.randomUUID().toString();
    private final ExecutorService worker=InferenceScheduler.worker("text-model");
    private final AtomicBoolean closed=new AtomicBoolean();
    private final AtomicBoolean providerReleased = new AtomicBoolean();
    private final AtomicBoolean warming=new AtomicBoolean();
    private volatile LanguageModel model;
    private volatile Request current;
    private long sequence;  // 仅通内使用。即使旧请求晚结算也沿用创建时的序号。
    private ModelProfile profile;
    private CallFailure blocked;
    private volatile boolean measured;
    private int lastWarm;
    private long warmMicros;

    MeteredModel(VoiceStore store, Function<ModelProfile,LanguageModel> factory,
                 Consumer<Runnable> dispatch, VoiceEvents events) {
        this(store,factory,dispatch,events,AtdTrace.OFF);
    }

    MeteredModel(VoiceStore store, Function<ModelProfile,LanguageModel> factory,
                 Consumer<Runnable> dispatch, VoiceEvents events,AtdTrace trace) {
        this.store=store;
        this.trace=trace;
        trace.ledger(callId);
        this.factory=factory;
        this.dispatch=dispatch;
        this.events=events;
    }

    void open(boolean observe,Consumer<CallFailure> complete) {
        worker.execute(()->{
            try {
                if (closed.get()) return;
                profile=store.load();
                trace.model(profile.model());
                model=factory.apply(profile);
                if (closed.get()) return;
                if (observe) {
                    try {
                        model.enableTiming();
                        measured=true;
                    } catch (RuntimeException unavailable) {
                        if (!trace.enabled()) throw unavailable;
                        // 日常通话不依赖可选的连接观测。绑定探针仍按原要求失败。
                    }
                }
                if (!closed.get()) dispatch.accept(() -> { if (!closed.get()) complete.accept(null); });
            } catch (RuntimeException e) {
                var reason=e instanceof StoreException err ? CallFailure.store(err) : CallFailure.CONFIGURATION;
                if (!closed.get()) dispatch.accept(() -> { if (!closed.get()) complete.accept(reason); });
            } finally {
                // 工厂可能晚于挂机返回，初始化线程与关闭线程之间只移交一次释放权。
                if (closed.get()) {
                    try { closeProvider(); }
                    catch (RuntimeException late) {
                        org.slf4j.LoggerFactory.getLogger(MeteredModel.class).warn(
                                "call={} stage=late_model_close failure={}", callId, late.getClass().getSimpleName());
                    }
                }
            }
        });
    }

    boolean warm() {
        if (closed.get() || model==null || current!=null || !warming.compareAndSet(false,true)) return false;
        try {
            worker.execute(()->{
                try {
                    if (!closed.get() && blocked==null && current==null) {
                        if (!measured) model.warm();
                        else {
                            long start=System.nanoTime();
                            lastWarm=2;
                            try { model.warm(); lastWarm=1; }
                            finally { warmMicros=TimeUnit.NANOSECONDS.toMicros(System.nanoTime()-start); }
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 预连接从不携带正文。失败只影响首字等待，不触发第二次推理。
                } finally { warming.set(false); }
            });
            return true;
        } catch (RejectedExecutionException e) {
            warming.set(false);
            return false;
        }
    }

    Request start(long id, boolean draft, List<Map<String,String>> messages, Reply listener) {
        return start(id,draft,messages,listener,0,0);
    }

    Request start(long id, boolean draft, List<Map<String,String>> messages, Reply listener,
                  long generation,long revision) {
        var request=new Request();
        long number=++sequence;
        if (current!=null) current.cancel();
        current=request;
        var timing=measured ? new RequestTiming() : null;
        worker.execute(()->{
            try { generate(request,id,draft,messages,listener,timing,number,generation,revision); }
            finally {
                dispatch.accept(()->{ if (current==request) current=null; });
            }
        });
        return request;
    }

    private void generate(Request request,long id,boolean draft,List<Map<String,String>> messages,Reply listener,
                          RequestTiming timing,long number,long generation,long revision) {
        if (closed.get() || request.cancelled) return;
        if (blocked!=null) {
            String code=blocked.code();
            dispatch.accept(()->{ if (!request.cancelled && !closed.get()) listener.failed(code); });
            return;
        }
        if (timing!=null) {
            if (trace.enabled()) timing.identify(number);
            timing.start(draft,lastWarm,warmMicros);
            lastWarm=0;
        }
        Reservation reservation=null;
        CallFailure terminal=null;
        LanguageModel.Finish finish=null;
        try {
            if (model==null) throw new StoreException(StoreException.Reason.DATABASE);
            request.call=model.prepare(messages);
            if (closed.get() || request.cancelled) return;
            String requestId=UUID.randomUUID().toString();
            long inputBound=request.call.inputBound();
            long reserveStart=timing==null ? 0 : System.nanoTime();
            try { reservation=store.reserve(profile,callId,requestId,inputBound); }
            finally { if (timing!=null) timing.elapsed("reserve_us",reserveStart); }
            if (closed.get() || !request.begin()) return;
            if (trace.enabled()) trace.event("model_request",id,-1,"",
                    Map.of("draft",draft,"requestNo",number,"generation",generation,"contextVersion",revision));
            finish=request.call.execute(delta -> {
                // 到期任务可能已进入会话队列。只在本请求上标记让行，不跨线程批准或播放正文。
                if (!delta.isBlank()) {
                    if (!request.receivedText) request.receivedText=true;
                    if (timing!=null) timing.first();
                }
                if (!request.cancelled && !closed.get() && !delta.isEmpty())
                    dispatch.accept(()->{
                        if (!request.cancelled && !closed.get()) listener.delta(delta);
                    });
            });
        } catch (StoreException e) {
            terminal=CallFailure.store(e);
        } catch (RuntimeException | IOException failure) {
            // 上游错误中可能含凭据或提交的正文。对外只提供分类，不自动重试。
            if (!closed.get() && !request.cancelled) terminal=CallFailure.provider(failure);
        } finally {
            if (reservation!=null) {
                try {
                    settle(request.call,reservation,id,draft,timing,number);
                } catch (RuntimeException unsettled) {
                    // 旧回答已撤回也必须封锁本通，不能让排队中的新请求继续扣费。
                    terminal=CallFailure.SETTLEMENT;
                    finish=null;
                }
            }
            if (timing!=null && !closed.get()) {
                try {
                    var event=timing.event(id,request.call);
                    dispatch.accept(()->events.send(event));
                } catch (RuntimeException ignored) {
                    // 可选遥测不得把已清算的模型回答改写成失败。
                }
            }
            if (terminal!=null) block(terminal,id);
        }
        var outcome=finish;
        String error=terminal==null ? "model" : terminal.code();
        dispatch.accept(()->{
            if (request.cancelled || closed.get()) return;
            if (outcome!=null) listener.finish(outcome);
            else listener.failed(error);
        });
    }

    private void block(CallFailure reason,long id) {
        if (blocked!=null) return;
        blocked=reason;
        dispatch.accept(()->{
            if (!closed.get()) events.send(Map.of("type","call.failed","reason",reason.code(),"id",id));
        });
    }

    private void settle(LanguageModel.Call call, Reservation reservation, long id, boolean draft,RequestTiming timing,long number) {
        var tokens=call.tokens();
        var usage=!call.mayHaveSent() ? Usage.unsent() : tokens==null ? Usage.unknown()
                : new Usage(Usage.State.ACTUAL,tokens.input(),tokens.output(),tokens.cached(),tokens.cacheWrites());
        long started=timing==null ? 0 : System.nanoTime();
        try { store.settle(reservation,usage); }
        finally { if (timing!=null) timing.elapsed("settle_us",started); }
        BigDecimal usd=switch (usage.state()) {
            case ACTUAL -> profile.settledCost(usage);
            case UNKNOWN -> reservation.reservedUsd();
            case UNSENT -> BigDecimal.ZERO;
        };
        var event=Map.<String,Object>of("type","usage","id",id,"draft",draft,"requestNo",number,
                "confirmed",usage.state()!=Usage.State.UNKNOWN,"usd",usd,
                "input",usage.inputTokens(),"output",usage.outputTokens());
        dispatch.accept(()->events.send(event));
    }

    private void closeProvider() {
        var provider = model;
        if (provider != null && providerReleased.compareAndSet(false, true)) provider.close();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        var cleanup = new CleanupAccumulator();
        var pending = current;
        if (pending != null) cleanup.attempt(pending::cancel);
        cleanup.attempt(this::closeProvider);
        // 挂机不能中断正在进行的预占清算。
        cleanup.attempt(worker::shutdown);
        cleanup.rethrowIfFailed();
    }
}
