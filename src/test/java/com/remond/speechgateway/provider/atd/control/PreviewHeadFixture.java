package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static org.mockito.Mockito.*;

/** 流式文字和耗时可控，审核、通话队列和设备线程使用正式组件。 */
final class PreviewHeadFixture implements AcousticInference {
    static final Map<String,Object> NORMAL=Map.of("text","出门要带什么？");
    static final Map<String,Object> FOLLOWUP=Map.of("text","那下雨时要带什么？",
            "transition","follow_up","history",List.of(Map.of("role","user","content","周末去散步。")),
            "reply_head",true);
    static final String FIRST="先把防水外套放进背包";
    static final String PREFIX=FIRST+"然后再把日用品";
    static final String REST="分开放好。";
    final BlockingQueue<Runnable> queue=new LinkedBlockingQueue<>();
    final InferenceScheduler scheduler;
    final List<Map<String,Object>> events=new ArrayList<>();
    final List<String> syntheses=new CopyOnWriteArrayList<>();
    final ReplyController controller;
    MeteredModel.Reply stream;
    volatile long durationMs,started,finished;
    long delivered,approved;
    int requests;

    PreviewHeadFixture(boolean enabled,boolean draftTts) {
        this(enabled,draftTts,null);
    }

    PreviewHeadFixture(boolean enabled,boolean draftTts,Runnable submitted) {
        var device=new InferenceScheduler(queue::add);
        scheduler=submitted==null ? device : spy(device);
        if (submitted!=null) doAnswer(invocation->{
            submitted.run();
            return invocation.callRealMethod();
        }).when(scheduler).schedule(any(),any(),any());
        var model=mock(MeteredModel.class);
        when(model.start(anyLong(),anyBoolean(),anyList(),any(),anyLong(),anyLong())).thenAnswer(invocation->{
            requests++;
            stream=invocation.getArgument(3);
            return new MeteredModel.Request();
        });
        String key="mjsip.atd.previewHead",old=System.getProperty(key);
        try {
            if (enabled) System.setProperty(key,"true");
            else System.clearProperty(key);
            controller=new ReplyController(model,this,new ReplyPolicy("请自然口答。",false),
                    scheduler,event->{
                        if (approved==0 && "reply.segment".equals(event.get("type"))) approved=System.nanoTime();
                        if ("tts.pcm".equals(event.get("type"))) delivered=System.nanoTime();
                        events.add(event);
                    },draftTts,true);
        } finally {
            if (old==null) System.clearProperty(key);
            else System.setProperty(key,old);
        }
    }

    void prepare(Map<String,Object> input) { controller.request(1,1,1,input,true,false); }
    void commit(Map<String,Object> input) { controller.request(1,1,1,input,false,requests>0); }
    void step() throws InterruptedException {
        var done=queue.poll(2,TimeUnit.SECONDS);
        if (done==null) throw new AssertionError("未收到推理回调");
        done.run();
    }
    List<String> segments() {
        return events.stream().filter(e->"reply.segment".equals(e.get("type"))).map(e->(String)e.get("text")).toList();
    }
    Map<String,Object> event(String name) {
        return events.stream().filter(e->name.equals(e.get("type"))).findFirst().orElseThrow();
    }
    void requestAudio() { controller.audio(1,segments().get(0)); }
    @Override public byte[] synthesize(String text,String language,double speed) throws IOException {
        started=System.nanoTime();
        syntheses.add(text);
        try { if (durationMs>0) Thread.sleep(durationMs); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
        finished=System.nanoTime();
        return new byte[]{(byte)syntheses.size(),1};
    }
    @Override public void check() {}
    @Override public String recognize(byte[] data,boolean brief) { throw new AssertionError(); }
    @Override public void close() { controller.invalidate(); scheduler.close(); }
}
