package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** 同一通电话的输入时钟、在播状态和事件回执。每个测试使用新实例。 */
abstract class OverlapCallFixture implements AtdTurns.Sink {
    final List<String> events=new ArrayList<>();
    long owner, now;
    boolean speaking=true;
    boolean onlyCue;
    String expectedReply;

    @Override public long inputTime() { return now; }
    @Override public boolean replying() { return speaking; }
    @Override public boolean audible() { return speaking; }
    @Override public boolean bodyStarted() { return speaking && !onlyCue; }
    @Override public boolean interruptReply(String reason) { speaking=false; events.add(reason); return true; }
    @Override public void listen(long epoch,long from) { owner=epoch; }
    @Override public void endWindow(long epoch) { events.add("window_end"); }
    @Override public void recognize(long epoch,long end,boolean terminal) {}
    @Override public void resumeRecognition(long epoch) { fail("unexpected resume"); }
    @Override public void prepare(long epoch,String text) { fail("unexpected draft"); }
    @Override public void discard(long epoch) { fail("unexpected cancellation"); }
    @Override public void commit(long epoch,String text,boolean reuse) {
        assertEquals(expectedReply,text);
        events.add("commit");
    }
    @Override public void trace(String kind,long at) { events.add(kind); }
    @Override public void waitForUser() { fail("unexpected wait"); }

    OverlapFloor begin() {
        events.clear();
        // 固定为旧的 responsivePause 对照组。联合开关由 BargeGuardTest 经实际装配入口覆盖。
        var floor=new OverlapFloor(this,true,true,false,true,false);
        floor.begin(true);
        return floor;
    }

    void voice(OverlapFloor floor,int start,int end) {
        for (int at=start;at<=end;at+=20) floor.voice(at);
    }

    boolean block(OverlapFloor floor,int at,String text) {
        return floor.block(at,at,true,false,text,0);
    }

    AtdTurns duringReply() {
        events.clear();
        expectedReply=null;
        now=0;
        speaking=true;
        return new AtdTurns(this,true,false,true,true,true,
                new AtdTurns.FollowUp(false,false,false,false,false,true));
    }

    void tick(AtdTurns turns,int at,String token,String... events) {
        now=Math.max(now,at);
        var tick=new ObjectMapper().createObjectNode().put("token",token).put("end_ms",at);
        var labels=tick.putArray("events");
        for (String event:events) labels.addObject().put("type",event).put("start_ms",0);
        turns.tick(tick);
    }
}
