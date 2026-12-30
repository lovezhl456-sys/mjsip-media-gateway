package com.remond.speechgateway.provider.atd;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.remond.speechgateway.provider.atd.AsrEndpoint.Decision.*;

class AsrEndpointTest {
    private final AsrEndpoint end=new AsrEndpoint(false);
    void silence(int from,int to,double level) {
        for (int t=from;t<=to;t+=20) end.frame(t,1000,false,level);
    }
    @Test void noClockJumpOrDuplicateCanStandForHeardSilence() {
        silence(1000,1100,0);
        silence(1600,2280,0);
        end.transcript(1700,1000,false,true);
        end.transcript(1800,1000,true,true);
        for (int i=0;i<180;i++) end.frame(2280,1000,false,0);
        assertEquals(LISTEN,end.decide(2280,1000,true,false));
        assertEquals(LISTEN,end.decide(3000,1000,true,false));
        silence(2300,2860,0);
        assertEquals(STABLE,end.decide(2860,1000,true,false));
        end.claim();
        assertEquals(LISTEN,end.decide(2860,1000,true,false));
        end.detectorLost();
        end.reset();
        assertTrue(end.alone());
        assertFalse(end.ownsEnd());
        assertFalse(end.stable(1000,2880));
    }

    @Test void requireDistinctCoverageAndTwoMatchingCurrentRevisions() {
        silence(1000,2280,0);
        end.transcript(1360,1000,false,true);
        end.transcript(1360,1000,true,true);
        assertEquals(LISTEN,end.decide(2280,1000,true,false));
        end.transcript(1550,1000,false,true);
        assertFalse(end.stable(1000,2280));
        end.transcript(2340,1000,true,true);
        assertFalse(end.stable(1000,2280));
        assertTrue(end.stable(1000,2340));
        end.transcript(2370,1000,true,false);
        assertFalse(end.stable(1000,2380));
    }

    @Test void backgroundAndCautiousCasesOnlyRequestFinal() {
        silence(1000,2280,72);
        end.transcript(1360,1000,false,true);
        end.transcript(1600,1000,true,true);
        assertEquals(LISTEN,end.decide(2280,1000,true,false));
        silence(2300,2920,72);
        assertEquals(FINALIZE,end.decide(2920,1000,true,false));
        assertEquals(LISTEN,end.decide(2920,1000,false,true));
        silence(2940,3560,72);
        assertEquals(FINALIZE,end.decide(3560,1000,false,true));
    }

    @Test void needThreeIndependentRevisionsOverTimeForShorterWait() {
        silence(1000,2200,0);
        end.transcript(1020,1000,false,true);
        end.transcript(1420,1000,true,true);
        end.transcript(1420,1000,true,true);
        assertEquals(LISTEN,end.decide(2200,1000,true,false));
        end.transcript(1700,1000,true,true);
        assertEquals(LISTEN,end.decide(2200,1000,true,true));
        assertEquals(STABLE,end.decide(2200,1000,true,false));
        end.transcript(1780,1000,false,true);
        assertEquals(LISTEN,end.decide(2200,1000,true,false));
    }

    @Test void fullAdviceAndExplanationsKeepLongerPauseAndFieldChecks() {
        silence(1000,2420,0);
        end.transcript(1020,1000,false,true);
        end.transcript(1420,1000,true,true);
        end.transcript(1700,1000,true,true);
        String text="第一次去徒步，背包怎么选？";
        assertFalse(end.reviewable(1000,2420,text));
        silence(2440,2440,0);
        assertTrue(end.reviewable(1000,2440,text));
        assertTrue(end.reviewable(1000,2440,"请讲讲怎样养护绿植。"));
        for (String q:new String[]{"那怎么办？","请解释我的收件地址怎么改。","实际金额是多少？","直接转账行吗？",
                "请问应该如何","展会允许带进去吗？","还要再补一项，","我想办八张卡。"})
            assertFalse(end.reviewable(1000,2440,q),q);
    }

    @Test void anotherOnsetStopsTheClock() {
        silence(1000,2260,0);
        end.frame(2280,1000,true,180);
        assertEquals(LISTEN,end.decide(2280,1000,false,false));
        silence(2300,3460,0);
        assertEquals(LISTEN,end.decide(3460,1000,false,false));
    }

    @Test void onlyIndependentCompleteQuestions() {
        assertTrue(AsrEndpoint.ordinary("文档需要怎样分类？"));
        for (String text:new String[]{"能吗？","如果明天可以，","不是，改成后天。","转八百五十元还是八百元？",
                "怎么取消订单？","告诉我刚才的第三步。","请确认办理。","这种情况如何"})
            assertFalse(AsrEndpoint.ordinary(text),text);
    }
}
