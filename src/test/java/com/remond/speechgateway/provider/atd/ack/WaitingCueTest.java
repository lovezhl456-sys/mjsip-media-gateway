package com.remond.speechgateway.provider.atd.ack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.phrase.PhraseSelector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WaitingCueTest {
    @TempDir Path temp;
    private final LinkedBlockingQueue<Runnable> loop=new LinkedBlockingQueue<>();
    private final AtomicInteger attempts=new AtomicInteger(),played=new AtomicInteger();
    private static byte[] clip(){
        byte[] raw=new byte[26000];
        for(int i=3001;i<18500;i+=2) raw[i]=12;
        return raw;
    }
    private WaitingCue service(String reply) throws Exception {
        return service(reply,CueTiming.DEFAULT_MS);
    }
    private WaitingCue service(String reply,int afterMs) throws Exception {
        for(String name:List.of("sort","wait","think")) Files.write(temp.resolve(name+".pcm"),clip());
        return new WaitingCue(new PhraseSelector(){
            public Optional<String> select(String text,List<String> choices) throws IOException {
                attempts.incrementAndGet();
                if(reply==null) throw new IOException("isolated");
                return Optional.of(reply);
            }
            public void cancel(){}
            public void close(){}
        },new CueLibrary(temp),loop::offer,new CueTiming(afterMs));
    }
    private boolean play(byte[] pcm) {
        played.incrementAndGet();
        assertEquals(0,pcm.length%960);
        return true;
    }
    private Runnable event()throws Exception {
        Runnable r=loop.poll(2,TimeUnit.SECONDS);
        assertNotNull(r);
        return r;
    }
    @Test void timeoutUsesSpeechClockAndAlsoLeavesCommitAChance(){
        var original=new CueTiming(2250);
        assertEquals(1250,original.delay(1000));
        assertEquals(450,original.delay(2000));
        assertEquals(2250,original.delay(-1));
        // 普通首问在停说后 1.1 秒提交，2.1 秒已有正式分句时，不应被九百多毫秒的短语挡住。
        assertTrue(1100+new CueTiming(CueTiming.DEFAULT_MS).delay(1100)>2100);
    }
    @Test void configuredDeadlineCannotReviveAReminderAfterAnswerWins() throws Exception {
        try(var cue=service("我想想。",800)) {
            assertEquals(800,cue.afterMs());
            cue.arm("正常问题",0,this::play);
            Runnable delivery=event();
            assertTrue(cue.cancel());
            delivery.run();
            cue.tick();
            assertEquals(0,played.get());
        }
    }

    @Test void immediateAnswerNeverWaitsForASelection() throws Exception {
        try(var cue=service("我理一下。")){
            cue.arm("什么问题",0,this::play);
            cue.cancel();
            assertEquals(0,attempts.get());
            assertEquals(0,played.get());
        }
    }
    @Test void pendingDeliveryCannotResumeAfterCancellationOrASecondTurn() throws Exception {
        try(var cue=service("我想想。")){
            cue.schedule("问题一",1,this::play);
            Runnable stale=event();
            cue.cancel();
            cue.schedule("问题二",1,this::play);
            stale.run();
            assertEquals(0,played.get());
            event().run();
            cue.schedule("问题三",1,this::play);
            assertEquals(1,played.get());
            assertEquals(2,attempts.get());
        }
    }
    @Test void callerClockAndDelayedCallbackShareOnePermission() throws Exception {
        try(var cue=service("我想想。")) {
            cue.schedule("需要等待的普通问题",1,this::play);
            Runnable delayed=event();
            cue.tick();
            cue.tick();
            delayed.run();
            assertEquals(1,played.get());
            cue.schedule("下一个问题",1,this::play);
            assertEquals(1,attempts.get());
        }
    }
    @Test void simpleJudgmentsDoNotPromiseToOrganizeAndCompoundQuestionsKeepTheirOptions() {
        for (String text:List.of("这个天气适合晾衣服吗？","瑜伽垫能用湿布擦吗", "是否需要另买笔芯？", "信封能不能折起来？")) {
            assertEquals(List.of("我想想。","稍等。"),CueLibrary.options(text),text);
        }
        for (String text:List.of("要准备什么？","要先晾干再装袋吗？","桌子和椅子都要换吗？",
                "先问问路，然后能去吗？","可以换时间吗？地点也能换吗？","怎么才能快一点？")) {
            assertEquals(CueLibrary.WORDS,CueLibrary.options(text),text);
        }
    }

    @Test void aResponseOutsideTheRequestedMenuIsNotPlayedAndDoesNotConsumeTheNextOpportunity() throws Exception {
        var reasons=new java.util.ArrayList<WaitingCue.Skip>();
        try(var cue=service("我理一下。")) {
            assertTrue(cue.schedule("浅色的鞋子更容易弄脏吗？",1,this::play,reasons::add));
            event().run();
            assertEquals(0,played.get());
            assertEquals(List.of(WaitingCue.Skip.NO_CHOICE),reasons);
            assertTrue(cue.schedule("怎么把衣物分类再打包？",1,this::play,reasons::add));
            event().run();
            assertEquals(1,played.get());
        }
    }

    @Test void aSimpleQuestionStillNeedsTheLocalResponseAndAnActiveTurn() throws Exception {
        for (boolean cancel:List.of(true,false)) {
            try(var cue=service("我想想。")) {
                assertTrue(cue.schedule("手洗更合适吗？",1,this::play,why->fail(why.name())));
                var delivery=event();
                if (cancel) assertTrue(cue.cancel());
                delivery.run();
                delivery.run();
                assertEquals(1,attempts.getAndSet(0));
                assertEquals(cancel ? 0 : 1,played.getAndSet(0));
            }
        }
    }

    @Test void approvedBodyCancelsEvenIfTheTimerIsQueued() throws Exception {
        try(var cue=service("我理一下。")) {
            cue.schedule("需要等待的问题",1,this::play);
            Runnable delayed=event();
            assertTrue(cue.cancel());
            cue.tick();
            delayed.run();
            assertEquals(0,played.get());
        }
    }

    @Test void emptyChoiceLateCallbackAndSelectorFailureHaveDifferentOutcomes() throws Exception {
        var seen=new java.util.ArrayList<WaitingCue.Skip>();
        for (String result:new String[]{"无",null,"我想想。"}) {
            try (var cue=service(result)) {
                assertTrue(cue.schedule("普通问题",1,this::play,seen::add));
                assertFalse(cue.schedule("重复",1,this::play,seen::add));
                var done=event();
                if ("我想想。".equals(result)) Thread.sleep(150);
                done.run();
                cue.tick();
                done.run();
            }
        }
        assertEquals(List.of(WaitingCue.Skip.NO_CHOICE,WaitingCue.Skip.UNAVAILABLE,WaitingCue.Skip.LATE),seen);
        assertEquals(0,played.get());
    }

    @Test void noPhantomScheduleWhenOnePhraseHasAlreadyPlayed() throws Exception {
        try (var cue=service("稍等。")) {
            assertTrue(cue.schedule("普通问题",1,this::play,r->fail("正常播放")));
            event().run();
            assertFalse(cue.arm("下一个问题",0,this::play,r->fail("没有二次安排")));
            assertEquals(1,played.get());
        }
    }

    @Test void failedOrUnsafeSelectionIsSilentAndCannotClaimDelivery() throws Exception {
        for(String result:new String[]{"无","已经办理。",null}) {
            try(var cue=service(result)){
                cue.schedule("问题",1,this::play);
                event().run();
                assertEquals(0,played.get());
            }
        }
        assertTrue(WaitingCue.local(temp.toString(),new ObjectMapper(),Runnable::run).isEmpty());
        assertThrows(IOException.class,()->CueLibrary.clip(new byte[30000]));
    }
}
