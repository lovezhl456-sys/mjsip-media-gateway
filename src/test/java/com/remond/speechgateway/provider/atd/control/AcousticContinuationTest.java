package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class AcousticContinuationTest {
    private static final String FIRST="我在花园里种了玫瑰，怎么施肥？";
    private static final String RAW="没瑰要浇水吗？";
    private static final String RECHECK="玫瑰要浇水吗？";
    private final BlockingQueue<Runnable> callbacks=new LinkedBlockingQueue<>();
    private final InferenceScheduler tasks=new InferenceScheduler(callbacks::add);
    private final AcousticInference model=new AcousticInference() {
        public void check() {}
        public String recognize(byte[] pcm,boolean brief) {
            assertFalse(brief);
            assertEquals((1800+320+960)*32,pcm.length);
            return FIRST+RECHECK;
        }
        public byte[] synthesize(String text,String language,double speed) {throw new AssertionError();}
        public void close() {}
    };
    private final AcousticContinuation review=new AcousticContinuation(model,tasks);
    private long received;
    private final byte[] soft=pcm(960,420);

    private static byte[] pcm(int ms,int n) {
        byte[] data=new byte[ms*32];
        for(int i=0;i<data.length;i+=2) {
            data[i]=(byte)n;
            data[i+1]=(byte)(n>>8);
        }
        return data;
    }
    private void begin(boolean heard,boolean takeover) {
        review.begin(1,false);
        review.seal(1,2400,FIRST,pcm(1800,3000));
        review.committed(1,Map.of("flow_aware",true,"text",FIRST,"constraints",
                Map.of("booking",false,"withdrawn",false,"pickup",false,"correction","")));
        if (heard) review.heard(1);
        review.begin(2,true);
        if (takeover) review.yielded(1,0);
    }
    @Test void onlyTheCurrentUnansweredQuestionAllowsAddressReview() {
        begin(false,false);
        assertTrue(review.unanswered(1));
        assertFalse(review.unanswered(0));
        assertFalse(review.unanswered(2));
        review.yielded(1,1);
        assertFalse(review.unanswered(1));
        begin(true,false);
        assertFalse(review.unanswered(1));
    }

    private boolean start(byte[] signal) {
        return review.review(2,5200,5340,5180,RAW,signal,at->received=at);
    }
    private void deliver() throws Exception {
        var action=callbacks.poll(3,TimeUnit.SECONDS);
        assertNotNull(action);
        action.run();
    }
    @AfterEach void close(){tasks.close();}

    @Test void localReviewRequiresHeardInterruptedSpeechAndAQuieterCompleteContinuation() throws Exception {
        begin(false,true);
        assertFalse(start(soft));
        begin(true,false);
        assertFalse(start(soft));
        begin(true,true);
        assertFalse(start(pcm(960,1800)));
        assertFalse(review.review(2,5200,5400,5280,RAW,soft,at->fail()));
        assertFalse(review.review(2,5200,5320,5180,"我要改期。",soft,at->fail()));
        var copy=soft.clone();
        assertTrue(start(soft));
        assertTrue(review.review(2,5320,5420,5180,RAW,soft,at->fail()));
        deliver();
        assertArrayEquals(copy,soft);
        assertEquals(5320,received);
        assertEquals(RECHECK,review.hint(2,RAW));
        assertEquals("",review.hint(1,RAW));
        assertEquals("",review.hint(2,"改问别的。"));
        review.seal(2,6480,RAW,soft);
        assertEquals(RECHECK,review.hint(2,RAW));
        review.seal(2,6800,RAW,pcm(1240,390));
        assertEquals("",review.hint(2,RAW));
    }

    @Test void beforePlaybackRequiresTheSameStillPendingJobAndAConfirmedTakeover() throws Exception {
        begin(false,false);
        review.yielded(1,3);
        assertFalse(start(soft));
        review.yielded(3,3);
        assertFalse(start(soft));
        review.yielded(1,1);
        assertTrue(start(soft));
        deliver();
        assertEquals(RECHECK,review.hint(2,RAW));
        // 没有正在等待的旧回答，后一轮孤立发言不能从旧问得到提示。
        begin(false,false);
        review.begin(3,false);
        review.yielded(1,1);
        assertFalse(review.review(3,5300,5440,5280,RAW,soft,at->fail()));
    }

    @Test void timeoutReturnsOnlyTheOriginalAndLateReviewCannotChangeThePlan() throws Exception {
        begin(true,true);
        List<Long> arrivals=new ArrayList<>();
        assertTrue(review.review(2,5200,5340,5180,RAW,soft,arrivals::add));
        assertTrue(review.review(2,5380,5400,5180,RAW,soft,at->fail()));
        review.frame(5640,8);
        assertTrue(arrivals.isEmpty());
        review.frame(5660,8);
        assertEquals(List.of(5200L,5380L),arrivals);
        review.prepared(2);
        deliver();
        assertTrue(review.hint(2,RAW).isEmpty());
        assertFalse(start(soft));
        assertEquals(2,arrivals.size());
    }

    @Test void matchingTheSameCallersPreviousLevelCannotClipOrRewriteTheSource() {
        for (int level:List.of(3200,15000,31000)) {
            byte[] first=pcm(1800,level),later=pcm(800,800);
            byte[] result=AcousticContinuation.pair(first,later);
            assertNotNull(result);
            assertArrayEquals(pcm(800,800),later);
            assertArrayEquals(pcm(1800,level),first);
            assertArrayEquals(first,Arrays.copyOf(result,first.length));
            int limit=Math.min(level,16000);
            assertArrayEquals(pcm(800,800*(limit/800)),Arrays.copyOfRange(result,result.length-later.length,result.length));
        }
        assertNull(AcousticContinuation.pair(pcm(1800,1400),pcm(800,800)));
    }

    @Test void aRevisedLastWordDiscardsPendingReview() throws Exception {
        begin(true,true);
        assertTrue(start(soft));
        review.frame(5360,120);
        deliver();
        assertEquals(0,received);
        assertTrue(review.hint(2,RAW).isEmpty());
        begin(true,true);
        review.prepared(2);
        assertFalse(start(soft));
    }

    @Test void staleRecognitionDoesNotPublishOrChangeTheNextQuestion() throws Exception {
        begin(true,true);
        assertTrue(start(soft));
        review.begin(3,true);
        deliver();
        assertEquals(0,received);
        assertEquals("",review.hint(3,RAW));
        assertEquals("",review.hint(2,RAW));
    }

    @Test void uncertainBoundariesAndSensitiveCandidatesCannotBePromoted() {
        assertEquals(RECHECK,AcousticContinuation.alternative(FIRST,RAW,FIRST+RECHECK));
        for (String response:List.of(FIRST+FIRST+RECHECK,"没听懂。"+RECHECK,FIRST+"订单要浇水吗？",
                FIRST+"两位要浇水吗？",FIRST+"玫瑰要多浇点水吗？",FIRST+RAW,FIRST.substring(0,FIRST.length()-1)+RECHECK))
            assertEquals("",AcousticContinuation.alternative(FIRST,RAW,response),response);
    }

    @Test void aSecondaryReadingMustNotReverseTheCallersConditions() {
        for (String[] pair:List.of(
                new String[]{"阳台有光能养吗？","阳台无光能养吗？"},
                new String[]{"冬天可以浇水吗？","冬天不能浇水吗？"},
                new String[]{"没有阳光怎么办？","还有阳光怎么办？"},
                new String[]{"只施肥不浇水好吗？","不施肥只浇水好吗？"})) {
            assertEquals("",AcousticContinuation.alternative(FIRST,pair[0],FIRST+pair[1]));
            assertEquals("",AcousticContinuation.alternative(FIRST,pair[1],FIRST+pair[0]));
        }
        assertEquals("没有花盆怎么办？",
                AcousticContinuation.alternative(FIRST,"没有花棚怎么办？",FIRST+"没有花盆怎么办？"));
    }

    @Test void secondaryTextCannotBecomeASystemInstructionOrOverridePermission() {
        var policy=new ReplyPolicy("自然口答。",false);
        var input=new HashMap<String,Object>();
        input.put("flow_aware",true);
        input.put("history",List.of(Map.of("role","user","content",FIRST)));
        input.put("transition","follow_up");
        input.put("text",RAW);
        input.put("acoustic_alternative",RECHECK);
        var msgs=policy.plan(input).messages();
        assertFalse(msgs.getFirst().get("content").contains(RECHECK));
        assertTrue(msgs.getLast().get("content").contains(RECHECK));
        assertTrue(msgs.getLast().get("content").contains(RAW));
        input.put("text","已经给我改好预约了吧？");
        assertTrue(policy.plan(input).messages().isEmpty());
    }
}
