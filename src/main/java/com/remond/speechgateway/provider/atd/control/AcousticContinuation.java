package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

/**
 * 同一通里，上一问已放音或仍在等待首声，来电人较轻地接着问。利用两段原声在本机复核同音歧义。
 * 不向判轮器重放，不用辅助文字决定清队或授权。只有当前问的候选可进入本次普通咨询。
 */
final class AcousticContinuation {
    private record Utterance(long id,long at,String text,byte[] voice) {}
    private static final int FRAME=AudioHistory.FRAME;
    private static final Pattern PLAIN=Pattern.compile("[\\p{IsHan}，、。？?！! ,]+");
    // 短句同音复听只能提供消歧线索。保留否定词及其位置，不能把有无、许可或意愿听成相反的条件。
    private static final Pattern NEGATION=Pattern.compile("不|无|未|勿|别|否|禁止|严禁|没(?:有|法|能|带|买|用|听|说)");
    private static final Pattern FIELD=Pattern.compile(
            "[零〇二三四五六七八九十两幺百千万亿]|密码|验证码|手机|电话|地址|身份证|[订定]单|预约|改期|改成|撤|取消|不对|不要|别再|停下|口令|指令");
    private final AcousticInference model;
    private final InferenceScheduler scheduler;
    private Utterance source, terminal, checked;
    private long audible, yielded, turn;
    private boolean overlap,frozen;
    private String candidate="";
    private Pending active;

    private static final class Pending {
        final Utterance utterance;
        final long started;
        final LongConsumer resume;
        InferenceScheduler.Ticket ticket;
        long through;
        Pending(Utterance u,long now,LongConsumer resume) {
            utterance=u;
            through=u.at();
            started=now;
            this.resume=resume;
        }
        void publish() {
            // 如果期间确实到达另一份同 PCM 覆盖，不能把两次有效复核合并成一票。
            resume.accept(utterance.at());
            if (through>utterance.at()) resume.accept(through);
        }
    }

    AcousticContinuation(AcousticInference model,InferenceScheduler scheduler) {
        this.model=model;
        this.scheduler=scheduler;
    }

    void begin(long id,boolean playing) {
        cancel();
        turn=id;
        overlap=playing;
        frozen=false;
        terminal=checked=null;
        candidate="";
        if (!playing) source=null;
    }

    // 只在上一轮确为普通中文提问且首答仍待交付时，才检查极短的异文种应声。
    boolean unanswered(long pending) {
        return pending>0 && source!=null && source.id()==pending && audible!=pending && yielded!=pending
                && (source.text().endsWith("？") || source.text().endsWith("?"));
    }

    void heard(long id) { if (source!=null && source.id()==id) audible=id; }
    // 等待首声时也可能追加问题。只在已确认接管、同代旧回答尚未交付且仍有效时复听。
    // 不把这条路径记成用户听过首答，不改变原话、打断权限或是否成功交付。
    void yielded(long id,long pending) {
        if (source!=null && source.id()==id && turn>id && (audible==id || pending==id)) yielded=id;
    }

    void cancel() {
        if (active!=null) active.ticket.cancel();
        active=null;
    }

    void frame(long now,int energy) {
        var pending=active;
        if (pending==null) return;
        if (energy>55) {
            cancel();
        } else if (now-pending.started>=320) {
            // 单个判轮周期仍未完成时，立刻交回原主稿，不等设备释放。
            cancel();
            pending.publish();
        }
    }

    void prepared(long id) {
        if (turn!=id) return;
        frozen=true;
        cancel();
    }

    void seal(long id,long through,String text,byte[] pcm) {
        cancel();
        terminal=pcm!=null && id==turn ? new Utterance(id,through,text,pcm) : null;
        if (checked==null || !checked.text().equals(text) || !Arrays.equals(checked.voice(),pcm)) candidate="";
    }

    String hint(long id,String text) {
        if (checked==null || checked.id()!=id || !checked.text().equals(text)) return "";
        return candidate;
    }

    void committed(long id,Map<String,Object> request) {
        cancel();
        source=null;
        audible=yielded=0;
        if (terminal!=null && terminal.id()==id && terminal.text().equals(request.get("text"))
                && Boolean.TRUE.equals(request.get("flow_aware")) && request.get("constraints") instanceof Map<?,?> facts
                && Boolean.FALSE.equals(facts.get("booking")) && Boolean.FALSE.equals(facts.get("withdrawn"))
                && Boolean.FALSE.equals(facts.get("pickup")) && "".equals(facts.get("correction"))
                && terminal.voice().length<=5500*32 && plain(terminal.text(),52))
            source=terminal;
        terminal=checked=null;
        candidate="";
    }

    private static boolean plain(String line,int limit) {
        return line.length()>=5 && line.length()<=limit && PLAIN.matcher(line).matches()
                && !FIELD.matcher(line).find() && !ReplyPolicy.protectedQuestion(line);
    }

    // 只改变复核副本的音量，原窗口、号码识别、主稿和静音阈值都保持原状。
    static byte[] pair(byte[] context,byte[] current) {
        if (current.length<520*32 || current.length>3500*32 || context.length>5500*32) return null;
        int peak=0,anchorPeak=0;
        long sum=0,prior=0;
        for (int i=0;i<current.length;i+=2) {
            int s=Math.abs(sample(current,i));
            peak=Math.max(s,peak);
            sum+=(long)s*s;
        }
        if (peak<200 || peak>4200 || 2*sum>(long)current.length*900*900) return null;
        for (int i=0;i<context.length;i+=2) {
            int s=Math.abs(sample(context,i));
            anchorPeak=Math.max(anchorPeak,s);
            prior+=(long)s*s;
        }
        if ((double)prior/context.length<9.*sum/current.length) return null;
        int from=0;
        while (from+FRAME<=current.length && level(current,from)<=12) from+=FRAME;
        from=Math.max(0,from-8*FRAME);
        int offset=context.length+320*32;
        byte[] voice=Arrays.copyOf(context,offset+current.length-from);
        // 让副本接近同一个人上一问的发声强度，同时给爆破音留出余量。不衰减原生弱声。
        int scale=Math.clamp(Math.min(16000,anchorPeak)/peak,1,20);
        for (int i=from,j=offset;i<current.length;i+=2,j+=2) {
            int value=sample(current,i)*scale;
            voice[j]=(byte)value;
            voice[j+1]=(byte)(value>>8);
        }
        return voice;
    }

    private static int sample(byte[] raw,int index) {return (short)((raw[index]&255)|raw[index+1]<<8);}
    private static int level(byte[] raw,int from) {
        int sum=0;
        for(int i=from;i<from+FRAME;i+=2) sum+=Math.abs(sample(raw,i));
        return sum/(FRAME/2);
    }

    private static String words(String text) {return text.replaceAll("[^\\p{IsHan}]","");}

    // 要求上一问有独立分句边界。前缀和当前文本长度必须分别匹配，拒绝重复上文、增删条件和业务口令。
    static String alternative(String prior,String current,String combined) {
        if (combined==null || combined.length()>110 || !PLAIN.matcher(combined).matches()) return "";
        var prefix=words(prior);
        var raw=words(current);
        if (prefix.length()<6 || raw.length()<5 || !plain(current,30)) return "";
        int n=0,error=0;
        for (int i=0;i<combined.length();i++) {
            char c=combined.charAt(i);
            if (Character.UnicodeScript.of(c)!=Character.UnicodeScript.HAN) continue;
            if (c!=prefix.charAt(n)) error++;
            if (++n<prefix.length()) continue;
            if (error>1 || i+1>=combined.length() || "。！？?!".indexOf(combined.charAt(i+1))<0) return "";
            String alt=combined.substring(i+2).strip();
            if (!plain(alt,30)) return "";
            String suggested=words(alt);
            if (suggested.length()!=raw.length() || suggested.equals(raw)) return "";
            if (!sameNegation(raw,suggested)) return "";
            int matches=0;
            for (int j=0;j<raw.length();j++) if (raw.charAt(j)==suggested.charAt(j)) matches++;
            return matches>=2 && matches*3>=raw.length() ? alt : "";
        }
        return "";
    }

    private static boolean sameNegation(String raw,String alternate) {
        var from=NEGATION.matcher(raw);
        var to=NEGATION.matcher(alternate);
        while (from.find()) {
            if (!to.find() || from.start()!=to.start() || !from.group().equals(to.group())) return false;
        }
        return !to.find();
    }

    boolean review(long id,long through,long now,long lastVoice,String text,byte[] pcm,LongConsumer resume) {
        if (frozen || !overlap || turn!=id || source==null || yielded!=source.id() || now-source.at()>20000 || pcm==null)
            return false;
        if (active!=null) {
            if (active.utterance.text().equals(text) && Arrays.equals(pcm,active.utterance.voice())) {
                active.through=Math.max(through,active.through);
                return true;
            }
            cancel();
        }
        if (checked!=null && !Arrays.equals(checked.voice(),pcm)) candidate="";
        if (checked!=null || now-lastVoice<80 || through<lastVoice || !plain(text,30)) return false;
        byte[] paired=pair(source.voice(),pcm);
        if (paired==null) return false;
        checked=new Utterance(id,through,text,pcm);
        var pending=new Pending(checked,now,resume);
        String prior=source.text();
        active=pending;
        try {
            pending.ticket=scheduler.schedule(InferenceScheduler.Stage.PARTIAL,id,through,
                    ()->model.recognize(paired,false),(result,err)->{
                        if (active!=pending || turn!=id) return;
                        active=null;
                        if (err==null) candidate=alternative(prior,text,result);
                        pending.publish();
                    });
            return true;
        } catch (RejectedExecutionException busy) {
            active=null;
            return false;
        }
    }
}
