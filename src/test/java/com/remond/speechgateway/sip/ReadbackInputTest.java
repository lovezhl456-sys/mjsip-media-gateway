package com.remond.speechgateway.sip;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ReadbackInputTest {
    private final ReadbackInput input = new ReadbackInput();
    private long time;
    private byte[] frame(int sample, boolean connected) {
        byte[] data = new byte[320];
        data[30] = (byte) sample;
        time += 20_000_000;
        return input.next(time, data, connected);
    }

    @Test void coversFailureDetectionThenSendsGapInOrderWithoutBursting() {
        for (int i=0;i<40;i++) assertEquals(0,frame(0,true)[30]);
        assertEquals(1,frame(1,true)[30]);
        for (int i=2;i<=18;i++) assertNull(frame(i,false));
        for (int i=1;i<=25;i++) assertEquals(i,frame(i+18,true)[30]);
    }

    @Test void silenceBeforeAndAfterGapDoesNotAddLastingDelay() {
        frame(0,true);
        for (int i=0;i<20;i++) frame(0,false);
        assertEquals(3,frame(3,true)[30]);
        frame(4,false);
        assertEquals(3,frame(0,true)[30]);
        assertEquals(4,frame(0,true)[30]);
        for (int i=0;i<26;i++) assertEquals(0,frame(0,true)[30]);
        assertEquals(5,frame(5,true)[30]);
    }

    @Test void externalCutDropsAllPendingAndPreCutAudio() {
        assertNull(frame(1,false));
        frame(2,true);
        frame(3,false);
        input.clear();
        assertNull(frame(4,false));
        assertEquals(5,frame(5,true)[30]);
    }

    @Test void boundedByFrameCountAndRealTime() {
        frame(1,true);
        for (int i=1;i<=70;i++) frame(i,false);
        assertEquals(22,frame(71,true)[30]);
        time+=1_000_000_000L;
        assertEquals(80,frame(80,true)[30]);
    }
}
