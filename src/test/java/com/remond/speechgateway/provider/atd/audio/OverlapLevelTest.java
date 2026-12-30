package com.remond.speechgateway.provider.atd.audio;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class OverlapLevelTest {
    private static byte[] audio(int value) {
        byte[] p=new byte[640];
        for (int i=0;i<640;i+=2) {
            p[i]=(byte)value;
            p[i+1]=(byte)(value>>8);
        }
        return p;
    }
    @Test void neverChangesOriginalAndNoGainForNoiseOrTheOpening() {
        var filter=new OverlapLevel();
        var low=audio(-250);
        for(int i=0;i<25;i++) {
            assertSame(low,filter.detector(low,false));
            var noise=audio(65);
            assertSame(noise,filter.detector(noise,true));
        }
        for(int i=0;i<2;i++) assertSame(low,filter.detector(low,true));
        assertArrayEquals(audio(-500),filter.detector(low,true));
        for(int i=0;i<5;i++) filter.detector(low,false);
        assertArrayEquals(audio(-1250),filter.detector(low,false));
        assertArrayEquals(audio(-250),low);
        for(int i=0;i<16;i++) filter.detector(audio(6),false);
        assertSame(low,filter.detector(low,false));
    }
    @Test void strongSpikesBlockGainForTheRestOfTheSpeech() {
        var filter=new OverlapLevel();
        for(int i=0;i<7;i++) filter.detector(audio(400),true);
        var peak=audio(400);
        peak[1]=(byte)0x80;
        assertSame(peak,filter.detector(peak,true));
        for(int i=0;i<10;i++) {
            var next=audio(220);
            assertSame(next,filter.detector(next,true));
        }
    }
}
