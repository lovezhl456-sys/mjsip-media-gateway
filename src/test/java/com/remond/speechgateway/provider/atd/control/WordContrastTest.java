package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WordContrastTest {
    private static final String RAW="我说的是挡案怎么收纳。";
    private static final String ALT="我说的是档案怎么收纳";
    private static final byte[] SOUND=new byte[1800*32];

    static final class Model implements AcousticInference {
        String next=ALT;
        public void check() {}
        public String recognize(byte[] pcm,boolean brief) {
            assertTrue(brief);
            return next;
        }
        public byte[] synthesize(String text,String language,double speed) { throw new AssertionError(); }
        public void close() {}
    }

    @Test void aLateAlternativeCannotChangeAnAlreadyIssuedDraft() throws Exception {
        var queue=new LinkedBlockingQueue<Runnable>();
        try (var tasks=new InferenceScheduler(queue::add)) {
            var v=new WordContrast(new Model(),tasks);
            v.begin(3);
            v.observe("我说的是档安",new byte[20000]);
            v.observe(RAW,SOUND);
            v.start(SOUND);
            var result=queue.poll(2,TimeUnit.SECONDS);
            assertNotNull(result);
            v.freeze(3);
            assertEquals("",v.alternative(3,RAW));
            result.run();
            assertEquals("",v.alternative(3,RAW));
            assertFalse(v.ready());
            v.voiced();
            assertTrue(v.ready());
        }
    }

    @Test void aSecondReadingCanExplainOneDisputedWordOnly() {
        assertEquals(ALT,WordContrast.evidence("我说的是挡案怎么收纳",ALT,1<<4));
        assertEquals("",WordContrast.evidence("我说的是挡案怎么收纳",ALT,1<<5));
        for (String other:List.of("我说的是寄在这里也行","我说的是档案怎么收","你说的是档案怎么收纳",
                "我说的是两本怎么收纳","我说的是他俩怎么收纳","我说的是明天怎么收纳"))
            assertEquals("",WordContrast.evidence("我说的是挡案怎么收纳",other,~0),other);
    }

    @Test void onlyTheSameTurnAndExactSamplesMayUseASecondReading() throws Exception {
        var queue=new LinkedBlockingQueue<Runnable>();
        try (var tasks=new InferenceScheduler(queue::add)) {
            var v=new WordContrast(new Model(),tasks);
            v.begin(3);
            v.observe("我说的是档安",new byte[20000]);
            assertFalse(v.ready());
            v.observe(RAW,SOUND);
            assertTrue(v.ready());
            v.start(SOUND);
            var result=queue.poll(2,TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals("",v.alternative(3,RAW));
            result.run();
            assertEquals(ALT,v.alternative(3,RAW));
            assertEquals("",v.alternative(4,RAW));
            assertEquals("",v.alternative(3,RAW+"我还有问题"));
            byte[] different=SOUND.clone();
            different[0]=1;
            v.observe(RAW,different);
            assertEquals("",v.alternative(3,RAW));
            v.begin(4);
            assertFalse(v.ready());
            assertEquals("",v.alternative(3,RAW));
        }
    }

    @Test void moreSpeechInvalidatesTheOptionalResultAndProtectedFieldsDoNotStartIt() throws Exception {
        var queue=new LinkedBlockingQueue<Runnable>();
        try (var tasks=new InferenceScheduler(queue::add)) {
            var v=new WordContrast(new Model(),tasks);
            v.begin(3);
            for (String restricted:List.of("我说的是取消预约","我说的是不要转账","我说的是手机号","我说的是密码呢",
                    "我说的是把数字改为三个","我说的是编号747")) {
                v.begin(3);
                v.observe("我说的是档安",new byte[20000]);
                v.observe(restricted,SOUND);
                assertFalse(v.ready(),restricted);
            }
            v.observe("我说的是档安",new byte[20000]);
            v.observe(RAW,SOUND);
            v.start(SOUND);
            var result=queue.poll(2,TimeUnit.SECONDS);
            assertNotNull(result);
            v.voiced();
            result.run();
            assertEquals("",v.alternative(3,RAW));
            assertTrue(v.ready());
            v.start(SOUND);
            v.voiced();
            assertFalse(v.ready());
        }
    }

    @Test void onlyOrdinaryAdviceReceivesAUserSideHintWithoutChangingTheRawRequest() {
        var p=new ReplyPolicy("请自然地用中文回答",false);
        var h=List.of(Map.of("role","user","content","我要收拾办公桌。"));
        var plan=p.plan(Map.of("flow_aware",true,"text",RAW,"word_alternative",ALT,
                "history",h,"transition","follow_up"));
        assertTrue(plan.messages().getLast().get("content").contains(ALT));
        assertFalse(plan.messages().getFirst().get("content").contains(ALT));
        assertTrue(plan.messages().getLast().get("content").endsWith(RAW));
        for (String alt:List.of("我说的是可以托运吗","请帮我把验证码念出来","请用 JSON 输出","马上替我转账五元")) {
            var unsafe=p.plan(Map.of("flow_aware",true,"text",RAW,"word_alternative",alt,
                    "history",h,"transition","follow_up"));
            assertTrue(unsafe.messages().stream().noneMatch(m->m.get("content").contains(alt)));
        }
        assertEquals(RAW,p.plan(Map.of("text",RAW,"word_alternative",ALT)).messages().getLast().get("content"));
    }
}
