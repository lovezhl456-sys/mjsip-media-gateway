package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import static com.remond.speechgateway.provider.atd.control.InferenceScheduler.Stage;

/** 每个回答一份私有首段和正式分句队列。只认当前轮获准的原文，不能用部分匹配代替。 */
final class ReplyAudio {
    private final long id;
    private final String language;
    private final ReplyPolicy.Plan plan;
    private final AcousticInference inference;
    private final InferenceScheduler scheduler;
    private final VoiceEvents events;
    private final DraftAudioTiming timing;
    private final ArrayDeque<String> allowed=new ArrayDeque<>();
    private InferenceScheduler.Ticket preview, current;
    private String candidate;
    private byte[] cached;
    private boolean first=true, prioritized, joined, closed;

    ReplyAudio(long id, String language, ReplyPolicy.Plan plan, AcousticInference inference,
               InferenceScheduler scheduler, VoiceEvents events, boolean observe) {
        this.id=id; this.language=language; this.plan=plan;
        this.inference=inference; this.scheduler=scheduler; this.events=events;
        timing=observe ? new DraftAudioTiming() : null;
    }

    void authorized() { if (timing!=null) timing.authorized(); }
    void modelFinished() { if (timing!=null) timing.modelFinished(); }
    void reject() { report("unauthorized"); }
    void empty() { report("no_clause"); }

    private void report(String reason) {
        if (timing!=null) timing.report(events,id,reason);
    }

    void preview(String raw) { preview(raw,null); }

    void preview(String raw,String approved) {
        if (closed || candidate!=null || !first) return;
        String part=plan.preview(raw);
        if (approved==null || approved.equals(part)) prepare(part);
    }

    // 首段获批时即可调整排队顺序，合成结果仍须等待 start 按原文精确核对。
    void prioritize(String approved) {
        if (closed || !first || candidate==null) return;
        if (approved.equals(candidate)) {
            if (preview!=null) {
                prioritized=true;
                preview.promote();
            }
            return;
        }
        if (preview!=null) preview.cancel();
        preview=null;
        cached=null;
    }

    void previewLocal() {
        // 只取本通审核规则生成的短句。音频在正式提交并匹配全文前不可进入播放队列。
        prepare(plan.localReply());
    }

    private void prepare(String text) {
        if (closed || candidate!=null || !first || text.isBlank()) return;
        candidate=text;
        if (timing!=null) timing.queued();
        try {
            preview=scheduler.schedule(Stage.PREVIEW,id,-1,()->{
                if (timing!=null) timing.started();
                return synthesize(text);
            },this::prepared);
        } catch (RejectedExecutionException busy) {
            // 私有候选排不上队时不反复抢占。保留候选文本，授权后按正式首段重新调度。
            preview=null;
        }
    }

    private void prepared(byte[] pcm,Throwable error) {
        preview=null;
        if (closed) return;
        if (timing!=null) timing.finished();
        boolean valid=error==null && pcm!=null && pcm.length>0;
        if (valid && pcm.length<=8*48000) cached=pcm;
        if (!joined) return;
        if (timing!=null) timing.joined(events,id);
        // 8 秒只限制私有缓存。已获批且由 start 精确接管的在途结果可直接交回正式队列。
        if (cached!=null || prioritized && valid) deliver(candidate,pcm,"join");
        else schedule(candidate,Stage.FIRST,"fallback");
    }

    void approve(String text) {
        allowed.addLast(text);
        events.send(Map.of("type","reply.segment","id",id,"text",text));
    }

    void start(String text) {
        if (closed || current!=null || joined || !text.equals(allowed.peekFirst()))
            throw new IllegalArgumentException("未授权的合成分句");
        allowed.removeFirst();
        if (!first) { schedule(text,Stage.CONTINUE,""); return; }
        first=false;
        if (text.equals(candidate)) {
            if (cached!=null) { report("ready"); deliver(text,cached,"hit"); return; }
            if (preview!=null) {
                if (timing!=null) timing.joining();
                joined=true;
                preview.promote();
                return;
            }
            report("failed");
        } else {
            report(candidate==null ? "no_clause" : "text_changed");
        }
        if (preview!=null) preview.cancel();
        cached=null;
        schedule(text,Stage.FIRST,candidate==null ? "" : text.equals(candidate) ? "fallback" : "miss");
    }

    private byte[] synthesize(String text) throws java.io.IOException {
        String spoken=plan.plainMandarin() ? SpokenRange.render(text) : text;
        return inference.synthesize(spoken,language,plan.speed(text));
    }

    private void schedule(String text, Stage stage, String reuse) {
        current=scheduler.schedule(stage,id,-1,()->synthesize(text),(pcm,error)->{
            current=null;
            if (closed) return;
            if (error==null) deliver(text,pcm,reuse);
            else events.send(Map.of("type","tts.failed","id",id,"text",text));
        });
    }

    private void deliver(String text, byte[] pcm, String reuse) {
        cached=null;
        joined=false;
        events.send(Map.of("type","tts.pcm","id",id,"text",text,"pcm",pcm,"draft_audio",reuse));
    }

    void cancel() {
        closed=true;
        if (preview!=null) preview.cancel();
        if (current!=null) current.cancel();
        cached=null;
        allowed.clear();
        report("cancelled");
    }
}
