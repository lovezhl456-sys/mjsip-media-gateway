package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/** 管理转写的归属和覆盖位置，模型进程无须保存长通话或推断业务意图。 */
final class RecognitionWindow {
    // 第一份短稿已有可能的实词时，只前移现有的第二次覆盖，不增加识别次数或改变主稿。
    private static final int[] OPENING_MARKS={440,520,840,1140,1630,2200};
    private static final int[] WEAK_MARKS={360,520,660,800,1040,1300,1630,2200};
    private static final int[] HINT_MARKS={440,610,840,1140,1630,2200};
    private static final int[] NONE={};
    private final AudioHistory audio=new AudioHistory();
    private final AcousticInference model;
    private final InferenceScheduler tasks;
    private final VoiceEvents sink;
    private final ConnectionHints hints;
    private final AcousticContinuation review;
    private final WordContrast contrast;
    private final boolean shortText, freshTail, alignTail;
    private int previousLevel, earlierLevel;
    private long hintVersion, owner, start, lastVoice, lastPull, revision, requested=-1;
    private long observedMs;
    private boolean weak, hintBusy, quietFrame;
    private int[] marks=NONE;
    private int mark;
    private byte[] previous;
    private String transcript;
    private Pending active;
    private long waiting=-1;
    private int speechAfterCheck=-1;
    private Runnable cancelMeasurement;
    private PendingQuestion pendingQuestion;

    private static final class Pending {
        final byte[] pcm;
        long through;
        boolean terminal;
        InferenceScheduler.Ticket ticket;
        Pending(byte[] pcm, long through, boolean terminal) {
            this.pcm=pcm; this.through=through; this.terminal=terminal;
        }
    }

    RecognitionWindow(AcousticInference model, InferenceScheduler tasks, VoiceEvents sink,
                      ConnectionHints hints, boolean shortText) {
        this(model,tasks,sink,hints,shortText,false);
    }

    RecognitionWindow(AcousticInference model, InferenceScheduler tasks, VoiceEvents sink,
                      ConnectionHints hints, boolean shortText, boolean freshTail) {
        this(model,tasks,sink,hints,shortText,freshTail,false);
    }

    RecognitionWindow(AcousticInference model, InferenceScheduler tasks, VoiceEvents sink,
                      ConnectionHints hints, boolean shortText, boolean freshTail, boolean alignTail) {
        this(model,tasks,sink,hints,shortText,freshTail,alignTail,null);
    }

    RecognitionWindow(AcousticInference model,InferenceScheduler tasks,VoiceEvents sink,
                      ConnectionHints hints,boolean shortText,boolean freshTail,boolean alignTail,
                      AcousticContinuation review) {
        this.review=review;
        contrast=review!=null && shortText && alignTail ? new WordContrast(model,tasks) : null;
        this.alignTail=alignTail;
        this.model=model; this.tasks=tasks; this.sink=sink; this.hints=hints; this.shortText=shortText;
        this.freshTail=freshTail;
    }

    void open(long id,long from,boolean overlap,boolean quiet) {
        open(id,from,overlap,quiet,false);
    }

    void open(long id,long from,boolean overlap,boolean quiet,boolean unanswered) {
        if (id<=owner || from<0 || from>audio.now() || from%20!=0)
            throw new IllegalArgumentException("识别起点无效");
        audio.validate(from,audio.now());
        reset();
        owner=id;
        // 过渡语可与来电重叠，正文却还没送达。保留原来的重叠短识别，同时允许未答时的双路复核。
        if (unanswered && !quiet && shortText && alignTail)
            pendingQuestion=new PendingQuestion(tasks,model);
        if (contrast!=null) contrast.begin(id);
        start=from;
        weak=quiet && overlap;
        lastPull=lastVoice=audio.now();
        marks=weak ? WEAK_MARKS : overlap ? HINT_MARKS : NONE;
        mark=0;
        hints.begin(from,overlap);
    }

    void end(long id) { if (owner==id) reset(); }

    String freezeAlternative(long id,String text) {
        if (contrast==null) return "";
        contrast.freeze(id);
        return contrast.alternative(id,text);
    }

    void reset() {
        if (contrast!=null) contrast.stop();
        if (review!=null) review.cancel();
        stopMeasurement();
        pendingQuestion=null;
        hintVersion++;
        if (active!=null) active.ticket.cancel();
        active=null;
        previous=null;
        transcript=null;
        waiting=requested=-1;
        speechAfterCheck=-1;
        quietFrame=false;
        observedMs=0;
        previousLevel=earlierLevel=0;
        owner=0;
    }

    void feed(byte[] pcm) {
        int energy=audio.append(pcm);
        if (owner==0) return;
        // 与近端连续三帧判定使用同一强音门槛，独立于识别器维护的较低活动门槛。
        quietFrame=energy<115;
        long now=audio.now(), length=now-start;
        if (energy>=(weak ? 14 : length>=6500 ? 56 : 75)) lastVoice=now;
        if (requested>=0) return;
        if (review!=null) review.frame(now,energy);
        if (energy>55 && pendingQuestion!=null) pendingQuestion.stop();
        if (contrast!=null && !weak && owner!=0 && requested<0) {
            if (energy>55) contrast.voiced();
            else if (!hintBusy && length<=4800 && now-lastVoice>=80 && now-lastVoice<=220
                    && (mark>=marks.length || length+180<marks[mark]) && contrast.ready())
                contrast.start(audio.slice(start,now,false,false));
        }
        if (requested>=0 || owner==0) return;
        // 只淘汰排在旧推理之后、尚未开始的静音复核。保留所有原始输入与正在运行的识别。
        if (waiting>=0 && speechAfterCheck>=0) {
            speechAfterCheck=quietFrame ? 0 : speechAfterCheck+1;
            if (speechAfterCheck>=3) {
                sink.send(Map.of("type","asr.superseded","id",owner,"through",waiting));
                waiting=-1;
                speechAfterCheck=-1;
            }
        }
        if (length>90000) { reset(); sink.send(Map.of("type","error")); return; }
        hints.progress(now,lastVoice);
        if (!hintBusy && mark<marks.length && length>=marks[mark]) {
            mark++;
            shortHint(owner,now);
        }
        long since=now-lastPull;
        // 语音明显衰减时，周期刷新可能刚好截在尾音内部，迫使完整尾音再排一次推理。
        // 仅合并已说满一段的周期部分稿，遇静音、回升或超过 4 帧立即复核。
        // 显式申请、定稿、弱声、短识别与首个窗口均不经过这个分支，不丢任何音频。
        boolean normal=alignTail && !weak && length>=800 && length<6500;
        boolean falling=normal && since>=360 && since<440 && energy>55 && earlierLevel>=115
                && energy<=previousLevel && 4*energy<=3*earlierLevel;
        // 强音连续下降，帧尾已低于近端门槛时，将下一次部分识别与后续收音重叠。
        // 只占用空闲窗口。任何额外的有效 PCM 仍须全文复核，不能用此预测给句末投票。
        boolean tail=normal && active==null && since>=200 && energy>=115
                && previousLevel>=3*energy && earlierLevel>=previousLevel && fading(pcm,energy);
        earlierLevel=previousLevel;
        previousLevel=energy;
        if (tail) {
            request(owner,now,false,false);
            return;
        }
        if (falling) return;
        if ((weak && length>=360 && length<=1240 && since>=220 && lastVoice>lastPull && waiting<0)
                || refreshDue(length,now-lastVoice,since)) request(owner,now,false,false);
    }

    private static boolean fading(byte[] pcm,int energy) {
        int end=AudioHistory.trailingLevel(pcm);
        // 帧首仍响时，整帧平均值会掩盖收尾。最后四分之一再降到均值的四分之一以下，
        // 且已低于近端发声门槛，才允许较响的帧提前开始部分识别。不裁掉这帧的任何样本。
        return end<115 && (energy<230 ? end<3*energy/4 : 4*end<energy);
    }

    private void shortHint(long id,long end) {
        byte[] audioSlice=audio.slice(start,end,weak,true);
        long version=hintVersion;
        hintBusy=true;
        tasks.brief(()->model.recognize(audioSlice,true),(text,error)->{
            hintBusy=false;
            if (error!=null || version!=hintVersion || owner!=id || requested>=0 || text.isBlank()) return;
            if (marks==HINT_MARKS && mark==1 && shortText && alignTail && Boolean.getBoolean("mjsip.atd.bargeGuard")
                    && ReplyPolicy.reviewOpening(text)) marks=OPENING_MARKS;
            sink.send(Map.of("type","asr.hint","id",id,"through",end,
                    "intent",ReplyPolicy.intent(text),"text",shortText && text.length()<=100 ? text : ""));
        });
    }

    private boolean refreshDue(long length, long quiet, long since) {
        if (length<300 || quiet>800) return false;
        if (length<6500) return since>=360;
        boolean costly=observedMs>=420;
        if (quiet>=(costly && since>=observedMs*1.5 ? 120 : 160))
            return since>quiet || since>=360;
        return since>=(costly ? Math.min(9600,Math.max(4800,10*observedMs)) : 4800);
    }

    void resume(long id) {
        if (id!=owner) return;
        stopMeasurement();
        if (review!=null) review.cancel();
        hints.resumed(audio.now());
        if (requested<0) return;
        requested=-1;
        if (active!=null) { active.ticket.cancel(); active=null; }
        request(id,audio.now(),false,false);
    }

    void request(long id,long end,boolean terminal,boolean explicit) {
        if (id==0 || id!=owner || requested>=0 && (requested==end || !terminal)) return;
        audio.validate(start,end);
        if (terminal) {
            if (contrast!=null) contrast.stop();
            if (review!=null) review.cancel();
            stopMeasurement(); hintVersion++; requested=end; waiting=-1;
        }
        else if (explicit) hints.eager(end);
        lastPull=audio.now();
        if (!terminal && active!=null) {
            // 同窗只保留最新的部分稿请求。收到定稿时不等周期刷新。
            // 同一覆盖既可能来自周期刷新，也可能来自静音复核。合并时保留周期刷新的请求资格。
            if (freshTail && (end<waiting || explicit && end<=active.through)) return;
            boolean onlyPause=waiting<0 || speechAfterCheck>=0;
            if (freshTail && waiting==end && explicit) return;
            waiting=end;
            speechAfterCheck=freshTail && onlyPause && explicit && !weak && end==audio.now() && quietFrame ? 0 : -1;
            return;
        }
        byte[] data=audio.slice(start,end,weak,false);
        if (active!=null) {
            if (Arrays.equals(active.pcm,data)) {
                active.through=end;
                active.terminal=true;
                active.ticket.prioritizeFinal();
                return;
            }
            active.ticket.cancel();
            active=null;
        }
        if (Arrays.equals(previous,data) || data.length==0) {
            if (terminal) sink.send(Map.of("type","asr.cached","id",owner,"through",end));
            result(end,terminal,data.length==0 ? "" : transcript);
            return;
        }
        if (terminal) sink.send(Map.of("type","asr.decoding","id",owner,"through",end));
        var task=new Pending(data,end,terminal);
        task.ticket=tasks.schedule(terminal ? InferenceScheduler.Stage.FINAL : InferenceScheduler.Stage.PARTIAL,id,end,
                ()->{
                    long begin=System.nanoTime();
                    String text=model.recognize(data,false);
                    return new Recognition(text,(System.nanoTime()-begin)/1_000_000);
                },(reply,err)->{
                    if (active!=task || id!=owner) return;
                    active=null;
                    if (err==null) {
                        previous=data;
                        transcript=reply.text();
                        if (data.length>=4500*32) observedMs=Math.min(2400,Math.max(reply.ms(),observedMs*3/4));
                        result(task.through,task.terminal,transcript);
                    } else if (task.terminal) {
                        sink.mark("asr.failed",id);
                        result(task.through,true,"");
                    }
                    long next=waiting;
                    waiting=-1;
                    if (next>=0 && requested<0) request(id,next,false,false);
                });
        active=task;
    }

    private record Recognition(String text,long ms) {}

    private void stopMeasurement() {
        if (pendingQuestion!=null) pendingQuestion.stop();
        if (cancelMeasurement!=null) cancelMeasurement.run();
        cancelMeasurement=null;
    }

    private void result(long end,boolean terminal,String text) {
        if (contrast!=null && !weak) contrast.observe(text,previous);
        if (review!=null) {
            if (terminal) review.seal(owner,end,text,previous);
            else if (review.review(owner,end,audio.now(),lastVoice,text,previous,
                    at->publish(at,false,text,false))) return;
        }
        // 普通短识别可能恰好先排队。只给未回答问题的复核使用原有 150 毫秒总预算，
        // 不跳过必要证据，也不抢占已在途的识别。过期或新声到达仍按原有规则撤销。
        if (pendingQuestion!=null && end>=lastVoice) {
            var current=pendingQuestion;
            if (current.review(previous,text,prompt->{
                if (current==pendingQuestion && (terminal ? requested==end : requested<0))
                    publish(end,terminal,text,false,prompt ? "address" : ReplyPolicy.intent(text));
            })) return;
        }
        // 尺寸复听与替换待执行识别相互独立，日常尾音检查也要保护停顿后的数字。
        if (terminal && (freshTail || alignTail) && shortText && !weak && !hintBusy && !text.isBlank()
                && ReplyPolicy.needsMeasurementCheck(text)) {
            byte[] tail=AudioHistory.measurementTail(previous);
            if (tail!=null) {
                long id=owner,version=hintVersion;
                try {
                    cancelMeasurement=tasks.brief(180,()->model.recognize(tail,true),shortResult->{
                        if (owner!=id || requested!=end || hintVersion!=version) return;
                        cancelMeasurement=null;
                        boolean conflict=shortResult!=null && !shortResult.isBlank()
                                && ReplyPolicy.measurementConflict(text,shortResult);
                        publish(end,true,text,conflict);
                    });
                    return;
                } catch (RejectedExecutionException unavailable) {
                    // 可选复核排不上时直接交回主稿。
                }
            }
        }
        publish(end,terminal,text,false);
    }

    private void publish(long end,boolean terminal,String text,boolean conflict) {
        publish(end,terminal,text,conflict,ReplyPolicy.intent(text));
    }

    private void publish(long end,boolean terminal,String text,boolean conflict,String intent) {
        var event=Map.<String,Object>of("type",terminal?"asr.final":"asr.partial","id",owner,"through",end,
                "revision",++revision,"text",text,"intent",intent);
        if (conflict) {
            var marked=new HashMap<>(event);
            marked.put("measurement_conflict",true);
            event=Map.copyOf(marked);
        }
        sink.send(event);
        if (!terminal) hints.partial(end,text);
    }
}
