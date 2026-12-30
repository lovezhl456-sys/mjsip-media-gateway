package com.remond.speechgateway.provider.atd.audio;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackWindowTest {
    @Test void nearEndSpeechOnlyChangesFutureSubmissions() {
        var a=new PlaybackWindow();
        assertEquals(3,a.capacity(80,false,false));
        assertEquals(2,a.capacity(120,false,true));
        assertEquals(2,a.capacity(200,false,false));
        assertEquals(3,a.capacity(220,false,false));
        assertEquals(2,a.capacity(280,true,false));
        assertEquals(3,a.capacity(300,false,false));
    }
    @Test void slowReceiptProtectsOnlyItsOwnTurn() {
        var a=new PlaybackWindow();
        a.receipt(100,10_000_000);
        for (long now=100;now<740;now+=20) {
            assertEquals(3,a.capacity(now,false,true));
            a.receipt(now,100_000);
        }
        assertEquals(2,a.capacity(740,false,true));
        assertEquals(3,new PlaybackWindow().capacity(740,false,false));
    }
}
