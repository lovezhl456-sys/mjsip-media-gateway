package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;

class MandarinTurnPolicyTest implements AtdTurns.Sink {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> log = new ArrayList<>();
    private final AtdTurns turns = new AtdTurns(this,true,true,true,true,true);
    long owner,now;
    boolean speaking;
    public long inputTime(){return now;}
    public void listen(long epoch,long from){owner=epoch;}
    public void recognize(long epoch,long until,boolean last){}
    public void resumeRecognition(long epoch){log.add("resume");}
    public void prepare(long epoch,String text){log.add("draft");}
    public void discard(long epoch){log.add("discard");}
    public void commit(long epoch,String text,boolean reuse){log.add("reply");}
    public boolean audible(){return speaking;}
    public boolean replying(){return speaking;}
    public void trace(String kind,long pos){log.add(kind);}
    public void waitForUser(){log.add("wait");}
    public boolean interruptReply(String why){log.add("stop");return true;}
    private void tick(int end,String token,String...events){
        now=end;
        var t=JSON.createObjectNode().put("token",token).put("end_ms",end);
        var a=t.putArray("events");
        for(String e:events)a.addObject().put("type",e).put("start_ms",0);
        turns.tick(t);
    }
    private void phrase(String s) {
        turns.voice(120); tick(320,"taken","turn_start"); turns.voice(580); tick(640,"turn_end","turn_end");
        turns.result(owner,1,640,s,true,"unknown");
    }
    @Test void connectorOrFillerOnly() {
        for(var v:List.of("然后就是。","等会还要，因为……","我准备，嗯","我需要","请帮我"))assertTrue(MandarinTurnPolicy.unfinished(v),v);
        for(var v:List.of("我需要两张票","什么是光合作用","请帮我查明天的天气","下一步怎么做","四","好","我准备好了","他就是老师"))assertFalse(MandarinTurnPolicy.unfinished(v),v);
    }
    @Test void opensAndExpiresOnce(){
        phrase("我准备，然后就是");
        for(int i=960;i<=3840;i+=320)tick(i,"silent");
        assertEquals(MandarinTurnPolicy.ENABLED ? 1 : 0,Collections.frequency(log,"continuation_wait"));
        assertEquals(!MandarinTurnPolicy.ENABLED,log.contains("reply"));
        tick(4160,"silent");tick(4480,"silent");
        assertEquals(1,Collections.frequency(log,"reply"));
    }
    @Test void resumeUsesNewFinalOnly(){
        phrase("我需要");
        tick(960,"silent");turns.voice(1110);
        assertTrue(log.contains("resume"));
        turns.result(owner,2,640,"旧定稿",true,"unknown");
        assertFalse(log.contains("reply"));
        tick(1280,"taken","turn_start"); tick(1600,"turn_end","turn_end");
        turns.result(owner,3,1600,"我需要两个人的位置",true,"unknown");
        assertEquals(1,Collections.frequency(log,"reply"));
    }
    @Test void completeIsUnchanged(){
        phrase("请问周末营业吗");assertTrue(log.contains("reply"));
    }
    @Test void provisionalStopsNoGeneration(){
        speaking=true;turns.voice(120);now=600;turns.voice(now);
        turns.result(owner,1,560,"那怎么判断",false,"unknown");
        assertEquals(MandarinTurnPolicy.ENABLED,turns.deferPlayback(600,true));
        assertEquals(MandarinTurnPolicy.ENABLED,log.contains("question_pause"));
        assertFalse(log.contains("stop"));
        assertFalse(turns.deferPlayback(760,true));
        assertEquals(MandarinTurnPolicy.ENABLED,log.contains("playback_resumed"));
    }
    @Test void noPauseForShortAgreementAsideOrStaleText(){
        for(var v:List.of("嗯","嗯嗯","说得太对了","妈妈你看","我在听","我要","哪里","那边怎么了"))
            assertFalse(MandarinTurnPolicy.provisional(v,700,100,680,640),v);
        assertFalse(MandarinTurnPolicy.provisional("那怎么",900,100,880,410));
        assertTrue(MandarinTurnPolicy.provisional("那怎么",600,100,590,540));
    }
}
