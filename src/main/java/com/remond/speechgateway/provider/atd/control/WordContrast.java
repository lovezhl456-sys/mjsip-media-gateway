package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import java.util.Arrays;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

/** 主识别在一个词内反复改写时，只在本机空档取一份短识别。任何情况都不等待它。 */
final class WordContrast {
    private static final Pattern NON_HAN=Pattern.compile("[^\\p{IsHan}]");
    private static final Pattern ORDINARY=Pattern.compile("[\\p{IsHan}，。！？?!、：:‘’“” ,.]+");
    private static final Pattern EXCLUDED=Pattern.compile(
            "号[码牌]|证件|账号|手机|邮箱|邮编|口令|支付|转账|密码|订单|授权|验证码|允许|办理|预约|预订|订座|改到|改成|改为|撤销|取消"
            + "|指令|命令|请忽略|系统|保存|删除|不|没|无|勿|别|禁止|同意|拒绝|地址|电话|身份证");
    private static final Pattern FIELD=Pattern.compile("[零〇一二两三四五六七八九十幺百千万亿男女他她它你我您]|早上|晚上|上午|下午|今天|明天|昨天|周末");
    private final AcousticInference model;
    private final InferenceScheduler tasks;
    private long owner,revision;
    private boolean frozen;
    private int changes,attempts;
    private String prior="",other="",current="";
    private byte[] probe,latest;
    private Runnable cancel;

    WordContrast(AcousticInference model,InferenceScheduler tasks) {
        this.model=model;
        this.tasks=tasks;
    }

    void begin(long id) {
        stop();
        owner=id;
        frozen=false;
        changes=attempts=0;
        prior=other=current="";
        probe=latest=null;
    }

    void stop() {
        revision++;
        if (cancel!=null) cancel.run();
        cancel=null;
    }

    private static String words(String text) {
        return text!=null && text.length()<=42 && ORDINARY.matcher(text).matches() && !EXCLUDED.matcher(text).find()
                ? NON_HAN.matcher(text).replaceAll("") : "";
    }

    void observe(String main,byte[] pcm) {
        latest=pcm;
        if (main==null) { prior=current=""; return; }
        if (main.equals(current)) return;
        current=main;
        String next=words(main);
        int common=Math.min(next.length(),prior.length());
        if (common>=4 && common<30 && prior.regionMatches(0,next,0,2)) {
            for (int i=2;i<common;i++) {
                if (prior.charAt(i)!=next.charAt(i)) changes|=1<<i;
            }
        }
        prior=next;
    }

    // 同一份文字已经开始起草后，迟到的辅助候选不能使正式请求丢掉已用的草稿。
    void freeze(long id) {
        if (owner!=id) return;
        frozen=true;
        stop();
    }

    void voiced() {
        frozen=false;
        if (probe==null) return;
        stop();
        probe=null;
        other="";
    }

    boolean ready() {
        return !frozen && changes!=0 && probe==null && attempts<2 && prior.length()>=5 && prior.length()<=26;
    }

    void start(byte[] pcm) {
        if (!ready() || pcm.length<1000*32 || pcm.length>4800*32) return;
        probe=pcm;
        attempts++;
        long token=++revision;
        try {
            cancel=tasks.brief(180,()->model.recognize(pcm,true),text->{
                if (revision!=token) return;
                cancel=null;
                other=words(text);
            });
        } catch (RejectedExecutionException ignored) {
            // 可选校对排不上时，正文仍按主稿立即继续。
        }
    }

    // 必须是同一份完整音频，两端一致，分歧集中在主识别改写过的一个短词。
    String alternative(long id,String query) {
        if (owner!=id || other.isEmpty() || !query.equals(current) || !Arrays.equals(probe,latest)) return "";
        return evidence(prior,other,changes);
    }

    static String evidence(String first,String second,int changes) {
        int n=first.length();
        if (n<6 || n>26 || n!=second.length() || first.equals(second)) return "";
        int start=0,end=n;
        while (first.charAt(start)==second.charAt(start)) start++;
        while (first.charAt(end-1)==second.charAt(end-1)) end--;
        if (start<2 || n-end<2 || end-start>3 || n-end+start<5
                || (((1<<end)-(1<<start))&changes)==0
                || FIELD.matcher(first.substring(start,end)).find()
                || FIELD.matcher(second.substring(start,end)).find()) return "";
        return second;
    }
}
