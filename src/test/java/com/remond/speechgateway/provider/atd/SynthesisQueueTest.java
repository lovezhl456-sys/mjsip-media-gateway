package com.remond.speechgateway.provider.atd;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SynthesisQueueTest {
    @Test void longListIsOrderedAndBoundedEvenWhenSynthesisOutrunsPlayback() {
        var queue=new SynthesisQueue();
        for (int i=0;i<27;i++) queue.add("segment "+i);
        int frames=0, segments=0, peak=0;
        // 每段 1.5 秒，合成比播放快。总长 40.5 秒，不能一次性塞进 36 秒的 PCM 队列。
        for (int tick=0;tick<27*75;tick++) {
            String s=queue.next(frames);
            if (s!=null) {
                assertEquals("segment "+segments++,s);
                assertNull(queue.next(0));
                assertFalse(queue.drained());
                queue.returned(s);
                frames+=75;
                peak=Math.max(frames,peak);
            }
            assertTrue(frames>0);
            frames--;
        }
        assertEquals(27,segments);
        assertTrue(peak<175);
        assertEquals(0,frames);
        assertTrue(queue.drained());
    }

    @Test void noOutOfOrderDuplicateOrUnrequestedSynthesis() {
        var queue=new SynthesisQueue();
        assertFalse(queue.hasSegments());
        queue.add("first");queue.add("next");
        assertTrue(queue.hasSegments());
        assertNull(queue.next(100));
        assertFalse(queue.drained());
        assertEquals("first",queue.next(99));
        assertThrows(IllegalArgumentException.class,()->queue.returned("next"));
        queue.returned("first");
        assertThrows(IllegalArgumentException.class,()->queue.returned("first"));
        assertFalse(queue.drained());
        assertEquals("next",queue.next(0));
        queue.returned("next");
        assertTrue(queue.hasSegments());
        assertTrue(queue.drained());
    }

    @Test void rejectsMalformedOrUnboundedText() {
        var queue=new SynthesisQueue();
        assertThrows(IllegalArgumentException.class,()->queue.add(" "));
        assertThrows(IllegalArgumentException.class,()->queue.add("x".repeat(1501)));
        for (int i=0;i<4;i++) queue.add("x".repeat(1024));
        assertThrows(IllegalArgumentException.class,()->queue.add("x"));
    }
}
