package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import com.remond.speechgateway.provider.atd.store.ModelProfile;
import com.remond.speechgateway.provider.atd.store.VoiceStore;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/** 每通独有的控制对象。外部只注入推理、文字模型工厂和账本，不在此处选择供应商。 */
public final class JavaSpeechController implements VoiceChannel {
    private final AcousticInference acoustic;
    private final InferenceScheduler tasks;
    private final MeteredModel text;
    private final VoiceEvents sink;
    private final AtdTrace trace;
    private final AtomicBoolean closed=new AtomicBoolean();
    private ConnectionHints hints;
    private ReplyController replies;
    private RecognitionWindow recognition;
    private AcousticContinuation review;
    private int initialized;
    private boolean initializationFailed, ending;
    private int failedReplies;
    private long waitingForDelivery;

    public JavaSpeechController(AcousticInference acoustic, VoiceStore store,
            Function<ModelProfile,LanguageModel> factory, Consumer<Runnable> dispatch,
            Consumer<Map<String,Object>> events) {
        this(acoustic,store,factory,dispatch,events,AtdTrace.OFF);
    }

    public JavaSpeechController(AcousticInference acoustic, VoiceStore store,
            Function<ModelProfile,LanguageModel> factory, Consumer<Runnable> dispatch,
            Consumer<Map<String,Object>> events,AtdTrace trace) {
        this.acoustic=acoustic;
        this.trace=trace;
        sink=events::accept;
        tasks=new InferenceScheduler(dispatch,trace);
        text=new MeteredModel(store,factory,dispatch,this::receive,trace);
    }

    @Override public void open(Settings s) {
        if (recognition!=null) throw new IllegalStateException("重复打开通话");
        hints=new ConnectionHints(text::warm,s.lowLatency(),s.refresh(),s.retain(),s.recheck());
        if (s.lowLatency() && s.prefetch() && Boolean.getBoolean("mjsip.atd.contextFocus"))
            review=new AcousticContinuation(acoustic,tasks);
        recognition=new RecognitionWindow(acoustic,tasks,sink,hints,s.shortAsr(),
                s.lowLatency() && s.prefetch() && Boolean.getBoolean("mjsip.atd.freshTail"),
                s.lowLatency() && s.prefetch() && Boolean.getBoolean("mjsip.atd.tailCheck"),review);
        boolean observe=trace.enabled() || s.binding()!=null && s.binding().matches("[0-9a-f]{64}");
        replies=new ReplyController(text,acoustic,new ReplyPolicy(s.instruction(),s.shortFollowup(),
                Boolean.getBoolean("mjsip.atd.compactAnswer")),
                tasks,this::receive,s.draftTts(),observe);
        text.open(observe,error->initialized(error,s.draftTts()));
        tasks.brief(()->{ acoustic.check(); return true; },
                (r,error)->initialized(error==null ? null : CallFailure.INFERENCE,s.draftTts()));
    }

    private void initialized(CallFailure error,boolean preview) {
        if (closed.get() || initializationFailed) return;
        if (error!=null) {
            initializationFailed=true;
            sink.send(Map.of("type","error","reason",error.code()));
        } else if (++initialized==2) {
            sink.send(Map.of("type","ready","draft_tts",preview));
        }
    }

    private void receive(Map<String,Object> event) {
        if (closed.get() || ending) return;
        String type=(String)event.get("type");
        if ("call.failed".equals(type)) {
            endWithNotice((long)event.get("id"),(String)event.get("reason"));
            return;
        }
        sink.send(event);
    }

    @Override public void delivery(long id,boolean audible) {
        // 文字流正常结束不能证明来电人已收到声音。每个正式回答最多记一次结果。
        if (closed.get() || ending || id<=0 || id!=waitingForDelivery) return;
        waitingForDelivery=0;
        if (audible && review!=null) review.heard(id);
        if (audible) failedReplies=0;
        else if (++failedReplies>=2) endWithNotice(id,CallFailure.MODEL_UNAVAILABLE.code());
    }

    private void endWithNotice(long id,String reason) {
        ending=true;
        recognition.reset();
        replies.invalidate();
        sink.send(Map.of("type","call.failed","id",id,"reason",reason));
        try {
            // 本地固定提示不进入对话历史、文字模型、预占或重试路径。
            tasks.schedule(InferenceScheduler.Stage.FIRST,
                    ()->acoustic.synthesize("抱歉，服务暂时不可用，请稍后再拨。","zh",1.0),
                    (pcm,error)->{
                        if (error!=null || pcm==null) sink.mark("notice.failed",id);
                        else sink.send(Map.of("type","notice.pcm","id",id,"pcm",pcm));
                    });
        } catch (RejectedExecutionException unavailable) {
            sink.mark("notice.failed",id);
        }
    }

    @Override public void input(byte[] pcm) { recognition.feed(pcm); }
    @Override public void listen(long id,long from,boolean overlap,boolean weak) {
        boolean unanswered=review!=null && review.unanswered(waitingForDelivery)
                && Boolean.getBoolean("mjsip.atd.bargeGuard");
        recognition.open(id,from,overlap,weak,unanswered);
        if (review!=null) review.begin(id,overlap || waitingForDelivery!=0);
    }
    @Override public void endWindow(long id) { recognition.end(id); }
    @Override public void resume(long id) { recognition.resume(id); }
    @Override public void recognize(long id,long end,boolean terminal) {
        recognition.request(id,end,terminal,true);
    }
    @Override public void reply(Action action,long id,long generation,long at,Map<String,Object> context) {
        if (ending || closed.get()) return;
        if (initialized!=2) throw new IllegalStateException("语音中控未就绪");
        hints.requested();
        long revision=((Number)context.get("context_version")).longValue();
        if (review!=null) {
            String second=review.hint(id,String.valueOf(context.get("text")));
            if (!second.isEmpty()) {
                context=new HashMap<>(context);
                context.put("acoustic_alternative",second);
            }
            if (second.isEmpty()) {
                String word=recognition.freezeAlternative(id,String.valueOf(context.get("text")));
                if (!word.isEmpty()) {
                    context=new HashMap<>(context);
                    context.put("word_alternative",word);
                }
            }
            if (action==Action.PREPARE) review.prepared(id);
            else review.committed(id,context);
        }
        if (action!=Action.PREPARE) waitingForDelivery=id;
        replies.request(id,generation,revision,context,action==Action.PREPARE,action==Action.COMMIT);
    }
    @Override public void prompt(long id, long generation, String line) {
        if (ending || closed.get()) return;
        if (initialized != 2) throw new IllegalStateException("语音中控未就绪");
        hints.requested();
        waitingForDelivery = id;
        replies.prompt(id, generation, line);
    }

    @Override public boolean awaitingText(long id,long generation) {
        return !ending && !closed.get() && replies.awaitingText(id,generation);
    }
    @Override public void synthesize(long id,String sentence) { replies.audio(id,sentence); }
    @Override public void cancel(long id,boolean draftOnly) {
        if (!draftOnly && review!=null) review.yielded(id,waitingForDelivery);
        stop(id,draftOnly);
    }
    private void stop(long id,boolean draftOnly) {
        if (!draftOnly && waitingForDelivery==id) waitingForDelivery=0;
        replies.cancel(id,draftOnly);
    }
    @Override public void retire(long id) { stop(id,false); }
    @Override public void invalidate() { waitingForDelivery=0; recognition.reset(); replies.invalidate(); }

    @Override public void close() {
        if (!closed.compareAndSet(false,true)) return;
        var cleanup = new CleanupAccumulator();
        cleanup.attempt(text::close);
        cleanup.attempt(tasks::close);
        cleanup.attempt(acoustic::close);
        cleanup.rethrowIfFailed();
    }
}
