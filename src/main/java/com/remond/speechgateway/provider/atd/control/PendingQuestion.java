package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import com.remond.speechgateway.provider.atd.policy.ListeningReport;
import java.util.Arrays;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 上一个普通问题还在等答复。极短主稿发生语种跳变或代词后只有应声时，要求独立短识别复核。
 * 不改原转写，不从这里清队。明确的动作、疑问、否定及一致的外语都交回常规路径。
 */
final class PendingQuestion {
    private static final Pattern FOREIGN=Pattern.compile(
            "[\\p{IsLatin}\\p{M}]{1,8}(?: [\\p{IsLatin}\\p{M}]{1,8})?[.。!！]?");
    private static final Pattern PARTICLES=Pattern.compile("[你您]?[嗯恩唔哦噢啊呀呐呢]{1,3}[。.!！]?");
    private final InferenceScheduler scheduler;
    private final AcousticInference model;
    private Runnable cancel;
    private byte[] checked;
    private String transcript;
    private boolean prompt;

    PendingQuestion(InferenceScheduler scheduler,AcousticInference model) {
        this.scheduler=scheduler;
        this.model=model;
    }

    static boolean uncertain(String text) {
        return text.length()<=18 && FOREIGN.matcher(text).matches()
                && text.chars().anyMatch(c->c>127 && Character.isLetter(c))
                && "unknown".equals(ReplyPolicy.intent(text));
    }

    static boolean address(String text) {
        return text!=null && text.length()<=8 && PARTICLES.matcher(text.strip()).matches();
    }

    // 分词不稳定时，不放宽整个附和词表。两份独立识别均须只有同一人称加完整应声。
    private static boolean social(String text) {
        if (text==null || text.length()<3 || text.length()>10 || "我你您".indexOf(text.charAt(0))<0
                || text.indexOf('？')>=0 || text.indexOf('?')>=0) return false;
        String rest=text.substring(1).replaceAll("[，。！,.! ]","");
        return rest.length()>=2 && rest.chars().allMatch(c->Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN)
                && "ack".equals(ReplyPolicy.intent(rest)) && "unknown".equals(ReplyPolicy.intent(text));
    }

    static boolean agree(String main,String other) {
        return social(main) && social(other) && main.charAt(0)==other.charAt(0)
                && main.charAt(1)==other.charAt(1);
    }

    void stop() {
        if (cancel!=null) cancel.run();
        cancel=null;
    }

    // 完整 PCM 一致的更新或定稿只用同一份复核。新增发声使旧的异步结果失效。
    boolean review(byte[] pcm,String text,Consumer<Boolean> done) {
        if (pcm==null || pcm.length==0 || pcm.length>2400*32) return false;
        // 只给完整自述增加复核机会。原有外语和极短语气的时长保护不变。
        boolean report=ListeningReport.needsReview(text) && "unknown".equals(ReplyPolicy.intent(text));
        if (!report && (pcm.length>900*32 || !uncertain(text) && !social(text))) return false;
        if (text.equals(transcript) && Arrays.equals(checked,pcm)) {
            done.accept(prompt);
            return true;
        }
        stop();
        try {
            cancel=scheduler.brief(150,()->model.recognize(pcm,true),shortText->{
                cancel=null;
                checked=pcm;
                transcript=text;
                prompt=report ? ListeningReport.confirmed(text,shortText)
                        : uncertain(text) ? address(shortText) : agree(text,shortText);
                done.accept(prompt);
            });
            return true;
        } catch (RejectedExecutionException busy) {
            return false;
        }
    }
}
