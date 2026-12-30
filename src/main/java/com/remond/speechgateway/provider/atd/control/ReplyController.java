package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.List;
import java.util.Map;

/** 模型可以提早起草。只有匹配本轮和原始上下文的正式提交可以授权分句、合成和播放。 */
final class ReplyController {
    private record Key(long id,long generation,long revision,ReplyPolicy.Plan plan) {}
    private final MeteredModel text;
    private final AcousticInference model;
    private final ReplyPolicy policy;
    private final InferenceScheduler tasks;
    private final VoiceEvents events;
    private final boolean preview, observe, previewHead;
    private long committed;
    private Job active;
    // 每个语音窗口至多起草一次。若短暂修订后原问恢复，只重新审核已经完整收到的正文。
    private record SpentDraft(Key key, String body, LanguageModel.Finish finish, String failure) {}
    private SpentDraft spent;

    ReplyController(MeteredModel text, AcousticInference model, ReplyPolicy policy, InferenceScheduler tasks,
                    VoiceEvents events, boolean preview, boolean observe) {
        this.text=text; this.model=model; this.policy=policy; this.tasks=tasks;
        this.events=events; this.preview=preview;
        this.observe=observe;
        previewHead=preview && Boolean.getBoolean("mjsip.atd.previewHead");
    }

    void request(long id,long generation,long revision,Map<String,Object> request,boolean draft,boolean reuse) {
        if (id<=committed || active!=null && id<active.key.id()) return;
        Key key=new Key(id,generation,revision,policy.plan(request));
        if (!draft) committed=id;
        if (!key.plan.localReply().isEmpty()) {
            // 准备阶段不占用文字接口，也不把草稿放进可播放队列。
            if (active==null || !active.key.equals(key)) {
                replace(id);
                if (draft && !preview) return;
                active=new Job(key,!draft);
                if (draft) active.audio.previewLocal();
            }
            if (draft) return;
            spent=null;
            // 只有上一份未获授权的相同任务才能记为本地命中。它不代表向文字模型发过请求。
            if (!active.authorized && observe) events.mark("reply.local.reuse",id);
            active.authorize();
            events.mark("reply.local",id);
            if (previewHead) active.audio.prioritize(key.plan.localReply());
            active.audio.approve(key.plan.localReply());
            events.send(Map.of("type","reply.done","id",id,"finish","stop"));
            return;
        }
        if (active!=null && active.key.equals(key) && !active.authorized) {
            if (draft) return;
            active.authorize();
            events.mark("draft.reuse",id);
            active.publish();
            return;
        }
        replace(id);
        if (spent!=null && spent.key.equals(key)) {
            if (draft) return;
            var prior=spent;
            spent=null;
            if (prior.finish==null) {
                // 旧请求已进入发送阶段，失败或已撤销时不重发。下一通或下一轮不受影响。
                events.send(Map.of("type","reply.failed","id",id,"reason",prior.failure));
                return;
            }
            active=new Job(key,true);
            active.raw.append(prior.body);
            active.finish=prior.finish;
            events.mark("draft.reuse",id);
            active.publish();
            return;
        }
        spent=null;
        if (reuse) events.mark("draft.miss",id);
        active=new Job(key,!draft);
        active.request=text.start(id,draft,key.plan.messages(),active,generation,revision);
    }

    void prompt(long id, long generation, String line) {
        if (id <= committed) throw new IllegalStateException("提示编号过期");
        var key = new Key(id, generation, 0, policy.playbook(line));
        replace(id);
        committed = id;
        spent = null;
        active = new Job(key, true);
        active.authorize();
        events.mark("reply.local", id);
        for (String segment : key.plan.localReply().split("(?<=[。？！!?])(?=[^。？！!?\\s])")) {
            active.audio.approve(segment);
        }
        events.send(Map.of("type", "reply.done", "id", id, "finish", "stop"));
    }

    boolean awaitingText(long id,long generation) {
        return active!=null && active.authorized && active.key.id==id && active.key.generation==generation
                && !active.first && active.finish==null && active.request!=null && active.request.awaitingText();
    }

    void audio(long id,String segment) {
        if (active!=null && active.key.id==id && active.authorized) active.audio.start(segment);
    }

    void cancel(long id,boolean onlyDraft) {
        if (active==null || active.key.id!=id || onlyDraft && active.authorized) return;
        if (onlyDraft) {
            var old=active;
            active=null;
            old.audio.cancel();
            if (old.request!=null && old.request.cancel()) {
                spent=new SpentDraft(old.key,old.finish==null ? "" : old.raw.toString(),old.finish,"draft_failed");
            }
        } else reset();
    }

    void invalidate() {
        spent=null;
        reset();
    }

    private void replace(long id) {
        // 同一轮换了代次、上下文或请求快照，旧候选失去授权。禁止按相似文本继承音频。
        if (active!=null && active.key.id==id && !active.authorized) active.audio.reject();
        reset();
    }

    private void reset() {
        Job previous=active;
        active=null;
        if (previous!=null) {
            if (previous.request!=null) previous.request.cancel();
            previous.audio.cancel();
        }
    }

    private final class Job implements MeteredModel.Reply {
        private final Key key;
        private final ReplyAudio audio;
        private final boolean continuePreview;
        private final StringBuilder raw=new StringBuilder();
        private List<String> published=List.of();
        private MeteredModel.Request request;
        private boolean authorized,first,draftText;
        private LanguageModel.Finish finish;

        Job(Key key,boolean authorized) {
            this.key=key;
            this.authorized=authorized;
            // 仅延续同一份已采用的起草任务。直接提交、撤回后重审和上下文替换不增加合成。
            continuePreview=previewHead && !authorized;
            audio=new ReplyAudio(key.id,policy.language(),key.plan,model,tasks,events,
                    preview && observe && !authorized);
        }

        void authorize() {
            authorized=true;
            audio.authorized();
        }

        @Override public void delta(String text) {
            if (active!=this || text.isEmpty()) return;
            // 空白片段保留在原文里，首字和取消提示只看非空白内容。
            if (!authorized && !draftText && !text.isBlank()) {
                draftText=true;
                events.mark("draft.first",key.id);
            }
            raw.append(text);
            if (raw.length()>3000) { failed("length"); return; }
            if (authorized) publish();
            else if (preview) audio.preview(raw.toString());
        }

        @Override public void finish(LanguageModel.Finish reason) {
            if (active!=this) return;
            finish=reason;
            audio.modelFinished();
            if (authorized) publish();
        }

        void publish() {
            boolean limited=finish==LanguageModel.Finish.LENGTH;
            String body=raw.toString();
            if (!first && !body.isBlank()) { first=true; events.mark("reply.first",key.id); }
            var allowed=key.plan.approved(body,finish!=null,limited,published);
            // 后续文本不能改变已经批准的分句。冲突时停止本轮，避免播出另一版后半句。
            if (allowed.size()<published.size() || !allowed.subList(0,published.size()).equals(published)) {
                failed("revision");
                return;
            }
            // 授权可能先于首段到达。只沿用原预览规则，不提前分句或释放音频。
            if (continuePreview && published.isEmpty()) {
                String head=allowed.isEmpty() ? null : allowed.get(0);
                if (finish==null && !body.isEmpty()) audio.preview(body,head);
                if (head!=null) audio.prioritize(head);
            }
            for (int i=published.size();i<allowed.size();i++) audio.approve(allowed.get(i));
            published=allowed;
            if (finish!=null) {
                String reason=published.isEmpty() ? "empty" : limited ? "length" : "stop";
                events.send(Map.of("type","reply.done","id",key.id,"finish",reason));
                if (published.isEmpty()) {
                    audio.empty();
                    reset();
                }
            }
        }

        @Override public void failed(String reason) {
            if (active!=this) return;
            if (!authorized) spent=new SpentDraft(key,"",null,reason);
            reset();
            events.send(Map.of("type",authorized ? "reply.failed" : "draft.failed","id",key.id,"reason",reason));
        }
    }
}
