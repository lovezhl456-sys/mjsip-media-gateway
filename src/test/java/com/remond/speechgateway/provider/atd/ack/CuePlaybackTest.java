package com.remond.speechgateway.provider.atd.ack;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CuePlaybackTest {
    @Test void retainedLeadInIsDistinctFromAReleasedSyllable() {
        var line=new CuePlayback();
        assertFalse(line.sent());
        for (int i=0;i<3;i++) line.offer(i==2);
        byte[] frame=new byte[960];
        frame[938]=95;
        line.receipt(frame);
        assertTrue(line.sent());
        assertFalse(line.voiced());
        frame[958]=-96;
        frame[959]=-1;
        line.receipt(frame);
        assertTrue(line.voiced());
        line.receipt(new byte[960]);
        assertTrue(line.voiced());
        assertTrue(line.finish());
        assertThrows(IllegalStateException.class,()->line.receipt(frame));
    }

    @Test void interruptDiscardsTheRestButWaitsForInFlightAudio() {
        var line=new CuePlayback();
        assertFalse(line.withdraw());
        for (int i=0;i<3;i++) line.offer(false);
        assertTrue(line.withdraw());
        assertFalse(line.withdraw());
        assertThrows(IllegalStateException.class,()->line.offer(false));
        for (int i=0;i<3;i++) {
            assertFalse(line.finish());
            assertTrue(line.draining());
            line.receipt(new byte[960]);
        }
        assertTrue(line.finish());
        assertFalse(line.draining());
        assertFalse(line.finish());
    }
    @Test void aPauseWithNoInFlightFramesStillCompletesOnce(){
        var line=new CuePlayback();
        line.offer(false);
        line.receipt(new byte[960]);
        assertFalse(line.finish());
        assertTrue(line.withdraw());
        assertTrue(line.finish());
        assertFalse(line.playing());
    }
    @Test void withdrawalFadesOneAlreadyBufferedCueFrameAndAccountsForItOnce() {
        var line=new CuePlayback();
        var sound=new byte[960];
        for(int i=1;i<sound.length;i+=2)sound[i]=-98;
        var original=sound.clone();
        line.offer(false);
        assertNull(line.fade(sound));
        line.offer(false);
        assertTrue(line.withdraw());
        byte[] cut=line.fade(sound);
        assertArrayEquals(original,sound);
        assertEquals(sound[1],cut[1]);
        int last=32768;
        for (int i=0;i<960;i+=2) {
            int level=Math.abs((short)((cut[i]&255)|(cut[i+1]<<8)));
            assertTrue(level<=last);
            last=level;
        }
        assertEquals(0,last);
        assertNull(line.fade(sound));
        line.receipt(sound);
        line.receipt(sound);
        assertFalse(line.finish());
        line.receipt(new byte[960]);
        assertTrue(line.finish());
        assertNull(line.fade(sound));
    }

    @Test void receiptForCompleteCueIsNotAWithdrawal(){
        var line=new CuePlayback();
        line.offer(true);
        assertFalse(line.withdraw());
        line.receipt(new byte[960]);
        assertTrue(line.finish());
        assertFalse(line.withdraw());
    }
}
