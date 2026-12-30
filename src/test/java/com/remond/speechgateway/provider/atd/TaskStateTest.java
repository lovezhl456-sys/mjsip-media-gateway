package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TaskStateTest {
    private static TaskState step(TaskState task,String text,long n) {
        return task.propose(text,TurnIntent.of(text,false),n).next();
    }
    private static TaskState first() {
        return step(TaskState.empty(),"预约周三下午三点，两个人，靠窗。",1);
    }

    @Test void correctionOnlyReplacesSpecifiedFields() {
        var s=step(first(),"改成周四，时间不变",3);
        assertEquals(new TaskState.Slot("周四",3,"周三"),s.fields().get("day"));
        assertEquals(new TaskState.Slot("下午三点",1,""),s.fields().get("time"));
        var next=step(s,"不是三个人，是两个人，改到周五",5);
        assertEquals("两个人",next.fields().get("party").value());
        assertEquals("周四",next.fields().get("day").previous());
        assertEquals("周五",next.fields().get("day").value());
        assertEquals(1,next.fields().get("seat").version());
        assertTrue(next.pending().isEmpty());
    }

    @Test void negativeAndAlternativesAreNotPositiveConfirmations() {
        var s=step(first(),"周四或者周五可以吗？不要靠窗。",2);
        assertEquals(Set.of("day","seat"),s.pending());
        assertEquals(Set.of("time","party"),s.fields().keySet());
        var changed=step(s,"不要取消预约，座位改到门口，周五吧。",5);
        assertEquals("门口",changed.fields().get("seat").value());
        assertTrue(changed.pending().isEmpty());
        assertFalse(changed.withdrawn());
    }

    @Test void informalRequestKeepsTheSeatAndDoesNotReadPeopleAsMinutes() {
        var first=step(TaskState.empty(),"想约本周四傍晚六点五个人坐在里面",1);
        assertTrue(first.booking());
        assertEquals("傍晚六点",first.fields().get("time").value());
        assertEquals("室内",first.fields().get("seat").value());
        var edit=step(first,"别取消，只改成三位，其余不变",3);
        assertTrue(edit.booking());
        assertEquals("三位",edit.fields().get("party").value());
        assertEquals("五个人",edit.fields().get("party").previous());
        assertEquals(first.fields().get("time"),edit.fields().get("time"));
        assertEquals(first.fields().get("seat"),edit.fields().get("seat"));
        assertEquals("本周四",edit.fields().get("day").value());
        assertFalse(step(TaskState.empty(),"我不想约明天",1).booking());
        assertFalse(step(TaskState.empty(),"我想约束一下输出",1).booking());
        var minutes=step(first,"时间改成下午3点15分，12个人，坐外面",3);
        assertEquals("下午3点15分",minutes.fields().get("time").value());
        assertEquals("室外",minutes.fields().get("seat").value());
    }

    @Test void cancellationNewBookingAndSideTask() {
        var s=first().propose("先问一下地址",TurnIntent.SWITCH,3);
        assertFalse(s.visible());
        assertEquals(Map.of(),s.facts().get("fields"));
        var hidden=step(s.next(),"周日开门吗",4);
        assertEquals("周三",hidden.fields().get("day").value());
        var back=step(hidden,"好，继续说吧",5);
        assertFalse(back.suspended());
        assertEquals(4,back.fields().size());
        var clear=step(back,"算了，不约了",6);
        assertTrue(clear.withdrawn());
        assertFalse(clear.booking());
        assertTrue(step(clear,"改成周五",7).fields().isEmpty());
        var fresh=step(back,"另订一个周日的预约",8);
        assertEquals(Set.of("day"),fresh.fields().keySet());
    }

    @Test void withdrawalDoesNotLeakOldPreferencesIntoFuturePrompts() {
        var d=new AtdDialogue();
        d.accept(d.request("预约明天三点"));
        d.finished("预约明天三点","明天三点",false);
        d.accept(d.request("取消预约"));
        d.finished("取消预约","好的，不继续了。",false);
        assertFalse(d.request("继续").messages().toString().contains("明天三点"));
        assertTrue(d.request("继续").update().next().withdrawn());
    }

    @Test void englishCountsClocksSeatsAndWordBudget() {
        var s=step(TaskState.empty(),"Reserve a table for three at 1:00 p.m. by the window.",1);
        assertEquals("1:00 p.m.",s.fields().get("time").value());
        assertEquals("three",s.fields().get("party").value());
        assertEquals("window",s.fields().get("seat").value());
        var edit=step(s,"Make it one pm for four people instead",2);
        assertEquals("one pm",edit.fields().get("time").value());
        assertEquals("four people",edit.fields().get("party").value());
        var words=step(edit,"Use exactly seven words for all your responses",3);
        assertEquals(7,words.propose("repeat your answer",TurnIntent.NORMAL,4).wordLimit());
        assertEquals(0,step(words,"No word limit",5).words());
        assertEquals(0,step(TaskState.empty(),"Only six words please",1).words());
        assertEquals(0,step(TaskState.empty(),"Always exactly 95 words",1).words());
        assertFalse(step(TaskState.empty(),"Make a table of my schedule for today.",1).booking());
    }

    @Test void uncommittedRequestsCannotWriteOrResurrectFields() {
        var d=new AtdDialogue();
        var discarded=d.request("周二晚上八点订位，三个人");
        var committed=d.request("周五预约，靠门");
        d.accept(committed);
        assertThrows(IllegalStateException.class,()->d.accept(discarded));
        assertThrows(IllegalStateException.class,()->d.accept(committed));
        d.finished("周五预约，靠门","假设是四位",false);
        var next=d.request("请再核对一遍");
        assertEquals(Set.of("day","seat"),next.update().next().fields().keySet());
        assertTrue(next.update().recall());
        Map<String,Object> payload=new HashMap<>();
        d.describe(payload,next);
        assertFalse(payload.get("constraints").toString().contains("四位"));
        assertTrue(new AtdDialogue().request("请核对").update().next().fields().isEmpty());
    }

    @Test void spokenPreferencesDoNotRequireAReservationVerbAndOnlyConfirmedChangesPersist() {
        var d=new AtdDialogue();
        var initial=d.request("明天晚上六点，五个人，靠窗。");
        assertTrue(initial.update().visible());
        assertEquals(4,initial.update().next().fields().size());
        assertTrue(d.request("四个人。").update().next().fields().isEmpty());
        d.accept(initial);
        d.finished("明天晚上六点，五个人，靠窗。","",true,true);
        var edit=d.request("不是六点，改七点，四个人。");
        assertEquals(TurnIntent.CORRECTION,edit.intent());
        assertEquals(Map.of("day","明天","time","晚上七点","party","四个人","seat","靠窗"),edit.update().facts().get("fields"));
        d.accept(edit);
        d.finished("不是六点，改七点，四个人。","",true,true);
        assertEquals("早上八点",d.request("改成早上八点").update().next().fields().get("time").value());
        assertEquals("14点",d.request("改成14点").update().next().fields().get("time").value());
        assertTrue(d.request("靠窗能保证吗？").update().visible());
        var withdraw=d.request("先不定了，换个问题。");
        assertEquals(TurnIntent.CANCEL,withdraw.intent());
        assertEquals("field_cleared",withdraw.update().event());
        d.accept(withdraw);
        d.finished("先不定了，换个问题。","好的，不再继续。",false);
        var next=d.request("为什么有彩虹？");
        assertFalse(next.messages().toString().contains("靠窗"));
        assertTrue(next.update().next().fields().isEmpty());
    }

    @Test void informalScheduleDetectionDoesNotGuessFromStoriesOrAlternatives() {
        assertTrue(step(TaskState.empty(),"明天晚上6点，5个人靠窗。",1).booking());
        for (String text:List.of("明天晚上六点我们五个人靠窗看日落。","明晚坐在窗边怎么样？","明天六点，四位还是五位，靠窗。",
                "明天晚上六点五个人","明天晚上六点五个人不要靠窗。","先不定了，换个问题。"))
            assertFalse(step(TaskState.empty(),text,1).booking(),text);
        assertNotEquals(TurnIntent.CANCEL,new AtdDialogue().request("先不定了，换个问题。").intent());
    }
}
