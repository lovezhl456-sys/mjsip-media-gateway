package com.remond.speechgateway.provider.atd;

import static com.remond.speechgateway.provider.atd.WeakSpeech.Step.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class WeakSpeechTest {
    private final WeakSpeech detector=new WeakSpeech(WeakSpeech.Mode.ACTIVE);
    private long now;
    private WeakSpeech.Step step(double amplitude,double crossings) {
        return detector.feed(now+=20,amplitude,crossings,false,true,true);
    }

    private void inhale() {
        for(int i=0;i<20;i++) step(2,.3);
        for(int i=0;i<16;i++) assertEquals(i==7?WATCH:NONE,step(36,.65));
        for(int i=0;i<7;i++) step(18,.43);
        for(int i=0;i<5;i++) assertEquals(i==4?HOLD:NONE,step(2,.21));
        assertTrue(detector.holding());
    }

    @Test void noiseAndEchoCannotClaim() {
        for(int i=0;i<90;i++) assertEquals(NONE,step(18,.49));
        for(int i=0;i<70;i++) assertEquals(NONE,detector.feed(now+=20,38,.09,true,true,true));
        assertFalse(detector.holding());
    }

    @Test void weakVoicingOpensOnlyDuringPlayback() {
        for(int i=0;i<12;i++)assertEquals(NONE,detector.feed(now+=20,29,.11,false,false,true));
        assertEquals(NONE,step(44,.12));
        assertEquals(NONE,step(47,.11));
        assertEquals(SOFT,step(48,.17));
        assertFalse(detector.holding());
    }

    @Test void quietAfterIdenticalPrefixResumesAndKeepsQueue() {
        inhale();
        for(int i=0;i<10;i++) assertEquals(NONE,step(2,.15));
        assertEquals(RESUME,step(2,.2));
        assertFalse(detector.holding());
    }

    @Test void independentVoiceAfterIdenticalPrefixCanConfirm() {
        inhale();
        for(int i=0;i<3;i++) assertEquals(NONE,step(4,.2));
        for(int i=0;i<3;i++) assertEquals(NONE,step(780,.08));
        assertEquals(CLAIM,step(770,.11));
        assertFalse(detector.holding());
    }

    @Test void noFrequencyCueInTelephoneAndNoHoldInShadow() {
        var shadow=new WeakSpeech(WeakSpeech.Mode.OBSERVE);
        for (int i=0;i<40;i++) {
            int v=i<18?42:i<28?14:0;
            double z=i<18?.62:.4;
            detector.feed(now+=20,v,z,false,true,false);
            shadow.feed(now,v,z,false,true,true);
            assertFalse(detector.holding());
            assertFalse(shadow.holding());
        }
    }
}
