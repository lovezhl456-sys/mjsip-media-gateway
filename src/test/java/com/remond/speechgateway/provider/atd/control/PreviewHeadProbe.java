package com.remond.speechgateway.provider.atd.control;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import static com.remond.speechgateway.provider.atd.control.PreviewHeadFixture.*;
import static com.remond.speechgateway.llm.LanguageModel.Finish.STOP;

/** 离线单独运行。逐对交替开关次序，保留实际时钟以检查定时误差。不计 SIP、播放器或音频质量。 */
final class PreviewHeadProbe {
    private record Sample(String name,boolean lead,String first,String last,int gap,int requestDelay,boolean already) {}
    private static final List<Sample> CASES=List.of(
            new Sample("plain",false,"先带上外套。再带上饮用水。","",0,0,false),
            new Sample("delayed_request",false,"先带上外套。再带上饮用水。","",0,40,false),
            new Sample("ascii_short",false,"先带上外套,"," 再带上饮用水。",50,0,false),
            new Sample("ascii_long",false,"先带上外套,"," 再带上饮用水。",220,0,false),
            new Sample("unbroken",false,PREFIX,REST,220,0,false),
            new Sample("natural_head",true,PREFIX,REST,220,0,false),
            new Sample("already_ready",false,"先带上外套。再带上饮用水。","",220,0,true),
            new Sample("protected",false,"先准备2件外套。","",0,0,false));

    public static void main(String[] args) throws Exception {
        if (args.length==1 && "--priority".equals(args[0])) {
            System.out.println("enabled,first_completed,pcm_ms,partial_ms,requests,syntheses");
            priority(false);
            priority(true);
            return;
        }
        if (args.length==1 && "--fixed".equals(args[0])) {
            System.out.println("scenario,enabled,commit_ms,last_ms,request_ms,submit_ms,ready_ms,pcm_ms,wait_ms,reuse,requests,syntheses");
            for (var s:CASES) if (!fixed(s,false).equals(fixed(s,true))) throw new AssertionError("正式分句发生变化");
            return;
        }
        int pairs=args.length==0 ? 8 : Integer.parseInt(args[0]);
        if (pairs<1 || pairs>100) throw new IllegalArgumentException("对照轮数超出范围");
        run(CASES.get(0),false,0);
        run(CASES.get(0),true,0);
        System.out.println("pair,scenario,enabled,commit_ms,first_ms,last_ms,approved_ms,request_ms,start_ms,done_ms,"
                +"pcm_ms,wait_ms,from_commit_ms,reuse,requests,syntheses");
        for (int pair=1;pair<=pairs;pair++) for (var sample:CASES) {
            boolean onFirst=pair%2==0;
            var a=run(sample,onFirst,pair);
            var b=run(sample,!onFirst,pair);
            if (!a.equals(b)) throw new AssertionError("正式分句发生变化");
        }
    }

    // 设备在分句获准后、正式请求前释放。两个真实排队任务按出队顺序分别赋予固定 80/160 ms。
    private static void priority(boolean enabled) throws Exception {
        try (var f=new PreviewHeadFixture(enabled,true)) {
            var partial=new java.util.ArrayList<String>();
            f.scheduler.schedule(InferenceScheduler.Stage.FINAL,()->true,(v,e)->{});
            f.prepare(NORMAL);
            f.stream.delta("先带上外套。");
            f.scheduler.schedule(InferenceScheduler.Stage.PARTIAL,()->"partial",(v,e)->partial.add(v));
            f.commit(NORMAL);
            f.step();
            f.requestAudio();
            f.step();
            boolean first=f.delivered!=0;
            f.step();
            if (f.delivered==0 || partial.size()!=1 || f.requests!=1 || !f.segments().equals(f.syntheses))
                throw new AssertionError("任务丢失或重复合成");
            System.out.printf(Locale.ROOT,"%s,%s,%d,%d,%d,%d%n",enabled,first?"audio":"partial",
                    first?160:240,first?240:80,f.requests,f.syntheses.size());
        }
    }

    // 对照中只使用一个待合成首段。记录真实调度入口，以固定延迟向通话线程交回任务，排除调度抖动。
    private static final class Clock {
        int now,submitted=-1;
        boolean returned;
        void submit() {
            if (submitted>=0) throw new AssertionError("首段重复合成");
            submitted=now;
        }
        void advance(PreviewHeadFixture f,int at) throws InterruptedException {
            if (!returned && submitted>=0 && submitted+160<=at) {
                f.step();
                returned=true;
            }
            now=at;
        }
    }

    private static List<String> fixed(Sample s,boolean enabled) throws Exception {
        var clock=new Clock();
        try (var f=new PreviewHeadFixture(enabled,true,clock::submit)) {
            var input=s.lead ? FOLLOWUP : NORMAL;
            f.prepare(input);
            if (!s.already) f.commit(input);
            f.stream.delta(s.first);
            clock.advance(f,s.gap);
            if (!s.last.isEmpty()) f.stream.delta(s.last);
            if (s.already) f.commit(input);
            f.stream.finish(STOP);
            int request=s.gap+s.requestDelay;
            clock.advance(f,request);
            if (f.delivered!=0) throw new AssertionError("未获放音权");
            f.requestAudio();
            if (f.delivered==0) clock.advance(f,clock.submitted+160);
            var segments=f.segments();
            if (f.delivered==0 || f.requests!=1 || !f.syntheses.equals(List.of(segments.get(0)))
                    || !String.join("",segments).equals(s.first+s.last)) throw new AssertionError("交付异常");
            System.out.printf(Locale.ROOT,"%s,%s,%d,%d,%d,%d,%d,%d,%d,%s,%d,%d%n",
                    s.name,enabled,s.already ? s.gap : 0,s.gap,request,clock.submitted,clock.submitted+160,
                    clock.now,clock.now-request,f.event("tts.pcm").get("draft_audio"),f.requests,f.syntheses.size());
            return segments;
        }
    }

    private static void advance(PreviewHeadFixture f,long until) throws InterruptedException {
        long left;
        while ((left=until-System.nanoTime())>0) {
            var callback=f.queue.poll(left,TimeUnit.NANOSECONDS);
            if (callback!=null) callback.run();
        }
    }

    private static List<String> run(Sample s,boolean enabled,int pair) throws Exception {
        try (var f=new PreviewHeadFixture(enabled,true)) {
            f.durationMs=160;
            var input=s.lead ? FOLLOWUP : NORMAL;
            f.prepare(input);
            long origin=System.nanoTime();
            if (!s.already) f.commit(input);
            long first=System.nanoTime();
            f.stream.delta(s.first);
            advance(f,first+TimeUnit.MILLISECONDS.toNanos(s.gap));
            long last=System.nanoTime();
            if (!s.last.isEmpty()) f.stream.delta(s.last);
            if (s.already) f.commit(input);
            f.stream.finish(STOP);
            advance(f,f.approved+TimeUnit.MILLISECONDS.toNanos(s.requestDelay));
            if (f.delivered!=0 || f.approved==0) throw new AssertionError("分句授权前出声或缺失分句");
            long request=System.nanoTime();
            f.requestAudio();
            if (f.delivered==0) f.step();
            var segments=f.segments();
            if (f.delivered==0 || f.requests!=1 || !f.syntheses.equals(List.of(segments.get(0)))
                    || !String.join("",segments).equals(s.first+s.last))
                throw new AssertionError("未交付、重复工作或文字不一致");
            if (pair>0) System.out.printf(Locale.ROOT,
                    "%d,%s,%s,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%s,%d,%d%n",
                    pair,s.name,enabled,ms(s.already ? last : origin,origin),ms(first,origin),ms(last,origin),
                    ms(f.approved,origin),ms(request,origin),ms(f.started,origin),ms(f.finished,origin),
                    ms(f.delivered,origin),ms(f.delivered,request),ms(f.delivered,s.already ? last : origin),
                    f.event("tts.pcm").get("draft_audio"),f.requests,f.syntheses.size());
            return segments;
        }
    }
    private static double ms(long end,long start) { return (end-start)/1_000_000d; }
}
