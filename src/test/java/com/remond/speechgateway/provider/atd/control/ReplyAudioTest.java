package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class ReplyAudioTest {
    private static final String FIRST="先检查外包装。";
    private static final ReplyPolicy POLICY=new ReplyPolicy("请用普通话回答。",false);
    private final ReplyPolicy.Plan plan=POLICY.plan(Map.of("text","寄包裹需要注意什么？"));
    private final List<Map<String,Object>> events=new ArrayList<>();
    private final BlockingQueue<Runnable> dispatch=new LinkedBlockingQueue<>();
    private final InferenceScheduler tasks=new InferenceScheduler(dispatch::add);
    private final CountDownLatch started=new CountDownLatch(1);
    private final CountDownLatch release=new CountDownLatch(1);
    private volatile boolean wait, failFirst, longFirst;
    private volatile int calls;
    private final AcousticInference inference=new AcousticInference() {
        public void check() {}
        public String recognize(byte[] pcm,boolean brief) { throw new AssertionError(); }
        public byte[] synthesize(String text,String language,double speed) throws IOException {
            int n=++calls;
            started.countDown();
            try {
                if (wait && !release.await(3,TimeUnit.SECONDS)) throw new IOException();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException(ex);
            }
            if (failFirst && n==1) throw new IOException();
            if (longFirst && n==1) return new byte[8*48000+2];
            return new byte[]{(byte)n,1};
        }
        public void close() {}
    };
    private final ReplyAudio audio=new ReplyAudio(7,"zh",plan,inference,tasks,events::add,true);

    @AfterEach void close() {
        release.countDown();
        tasks.close();
    }

    private void step() throws Exception {
        var task=dispatch.poll(3,TimeUnit.SECONDS);
        assertNotNull(task);
        task.run();
    }

    private void start(String sentence) {
        audio.authorized();
        audio.approve(sentence);
        audio.start(sentence);
    }

    private Map<String,Object> only(String type) {
        var matches=events.stream().filter(e->type.equals(e.get("type"))).toList();
        assertEquals(1,matches.size());
        return matches.get(0);
    }

    private Map<?,?> timing(String expected) {
        var event=only("draft.audio");
        assertEquals(Set.of("type","id","reason","timing"),event.keySet());
        assertEquals(7L,event.get("id"));
        assertEquals(expected,event.get("reason"));
        var fields=(Map<?,?>)event.get("timing");
        assertTrue(fields.containsKey("decision_at_us"));
        assertTrue(fields.values().stream().allMatch(value->value instanceof Long n && n>=0));
        return fields;
    }

    private void ordered(Map<?,?> fields,String... keys) {
        long prior=-1;
        for (String key:keys) {
            assertTrue(fields.get(key) instanceof Long n && n>=prior,key);
            prior=(long)fields.get(key);
        }
    }

    @Test void waitingPreviewIsPromotedAndJoinedOnce() throws Exception {
        // 设备尚在等上一任务的完成回调。无需依赖线程调度速度来构造排队。
        tasks.schedule(InferenceScheduler.Stage.FINAL,()->true,(ok,error)->{});
        audio.preview(FIRST);
        start(FIRST);
        assertEquals(0,calls);
        step();
        step();
        assertEquals("join",only("tts.pcm").get("draft_audio"));
        assertEquals(1,calls);
        ordered(timing("queued"),"queued_at_us","authorized_at_us","decision_at_us","started_at_us","finished_at_us");
    }

    @Test void activePreviewFinishesAfterAuthorizationWithoutResubmission() throws Exception {
        wait=true;
        audio.preview(FIRST);
        assertTrue(started.await(2,TimeUnit.SECONDS));
        start(FIRST);
        release.countDown();
        step();
        assertEquals("join",only("tts.pcm").get("draft_audio"));
        assertEquals(1,calls);
        ordered(timing("running"),"queued_at_us","started_at_us","authorized_at_us","decision_at_us","finished_at_us");
    }

    @Test void cachedAudioRemainsPrivateUntilTheIdenticalSentenceIsAuthorized() throws Exception {
        audio.preview(FIRST);
        step();
        assertTrue(events.isEmpty());
        audio.modelFinished();
        audio.authorized();
        audio.approve(FIRST);
        assertThrows(IllegalArgumentException.class,()->audio.start("先检查外包装"));
        audio.start(FIRST);
        assertEquals("hit",only("tts.pcm").get("draft_audio"));
        ordered(timing("ready"),"queued_at_us","started_at_us","finished_at_us","authorized_at_us","decision_at_us");
        assertEquals(1,calls);
    }

    @Test void protectedSentenceWaitsForApprovalWithNoCandidate() throws Exception {
        String number="四人适合1.2米的餐桌。";
        audio.preview(number);
        audio.modelFinished();
        assertEquals(0,calls);
        start(number);
        step();
        assertEquals("",only("tts.pcm").get("draft_audio"));
        assertEquals(Set.of("final_at_us","authorized_at_us","decision_at_us"),timing("no_clause").keySet());
    }

    @Test void changedTextCannotReuseCachedAudio() throws Exception {
        audio.preview(FIRST);
        step();
        String replacement="请核对包裹。";
        start(replacement);
        step();
        timing("text_changed");
        assertEquals("miss",only("tts.pcm").get("draft_audio"));
        assertEquals(replacement,only("tts.pcm").get("text"));
        assertArrayEquals(new byte[]{2,1},(byte[])only("tts.pcm").get("pcm"));
    }

    @Test void failedPreviewRetriesOnlyAfterApproval() throws Exception {
        failFirst=true;
        audio.preview(FIRST);
        step();
        assertTrue(events.isEmpty());
        start(FIRST);
        step();
        timing("failed");
        assertEquals("fallback",only("tts.pcm").get("draft_audio"));
        assertEquals(2,calls);
    }

    @Test void longResultAlreadyTakenOverByTheExactRequestNeedsNoSecondSynthesis() throws Exception {
        longFirst=true;
        wait=true;
        audio.preview(FIRST);
        assertTrue(started.await(2,TimeUnit.SECONDS));
        audio.authorized();
        audio.prioritize(FIRST);
        audio.approve(FIRST);
        audio.start(FIRST);
        release.countDown();
        step();
        assertEquals("join",only("tts.pcm").get("draft_audio"));
        assertEquals(8*48000+2,((byte[])only("tts.pcm").get("pcm")).length);
        assertEquals(1,calls);
    }

    @Test void longResultBeforePlaybackRequestCannotRemainInPrivateStorage() throws Exception {
        longFirst=true;
        audio.preview(FIRST);
        audio.authorized();
        audio.prioritize(FIRST);
        audio.approve(FIRST);
        step();
        assertTrue(events.stream().noneMatch(e->"tts.pcm".equals(e.get("type"))));
        audio.start(FIRST);
        step();
        assertEquals("fallback",only("tts.pcm").get("draft_audio"));
        assertEquals(2,calls);
    }

    @Test void saturatedQueueSkipsPrivateWorkUntilAuthorized() throws Exception {
        for (int i=0;i<9;i++)
            tasks.schedule(InferenceScheduler.Stage.FINAL,()->true,(ok,error)->{});
        audio.modelFinished();
        assertDoesNotThrow(()->audio.preview(FIRST));
        for (int i=0;i<9;i++) step();
        audio.preview(FIRST);
        assertEquals(0,calls);
        start(FIRST);
        step();
        assertFalse(timing("failed").containsKey("started_at_us"));
        assertEquals("fallback",only("tts.pcm").get("draft_audio"));
        assertEquals(1,calls);
    }

    @Test void saturatedQueueKeepsLocalAndStreamingAnswersAvailableForFormalPlayback() throws Exception {
        for (int i=0;i<9;i++)
            tasks.schedule(InferenceScheduler.Stage.FINAL,()->true,(ok,error)->{});
        var restricted=POLICY.plan(Map.of("text","充电宝可以托运吗？"));
        assertFalse(restricted.localReply().isBlank());
        var local=new ReplyAudio(8,"zh",restricted,inference,tasks,events::add,true);
        assertDoesNotThrow(local::previewLocal);
        assertDoesNotThrow(()->audio.preview(FIRST));
        for (int i=0;i<9;i++) step();
        assertTrue(events.isEmpty());
        assertEquals(0,calls);
        local.authorized();
        local.approve(restricted.localReply());
        local.start(restricted.localReply());
        step();
        assertEquals(restricted.localReply(),only("tts.pcm").get("text"));
        events.clear();
        start(FIRST);
        step();
        assertEquals(FIRST,only("tts.pcm").get("text"));
        assertEquals(2,calls);
    }

    @Test void cancellationDiscardsAnInFlightJoin() throws Exception {
        wait=true;
        audio.preview(FIRST);
        assertTrue(started.await(2,TimeUnit.SECONDS));
        start(FIRST);
        audio.cancel();
        release.countDown();
        step();
        timing("cancelled");
        assertTrue(events.stream().noneMatch(e->"tts.pcm".equals(e.get("type"))));
    }
}
