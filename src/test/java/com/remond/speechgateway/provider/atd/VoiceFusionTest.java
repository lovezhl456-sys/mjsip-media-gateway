package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import com.remond.speechgateway.provider.atd.audio.VoiceFusion;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

class VoiceFusionTest {
    @Test void needsTwoIndependentDetectorsThenThreeRealOnsetFrames() {
        var voice=new VoiceFusion();
        var vad=new NearSpeech();
        byte[] quiet=new byte[640];
        for(int k=0;k<320;k++) quiet[2*k]=(byte)46;
        voice.input(true,true,220);
        assertFalse(vad.voiced(quiet,20,false,voice));
        voice.input(true,false,970);
        assertFalse(vad.voiced(quiet,40,false,voice));
        for(int i=0;i<3;i++) {
            voice.input(true,true,970);
            assertTrue(vad.voiced(quiet,60+i*20,false,voice));
            assertEquals(i==2,vad.sustained());
        }
        voice.input(false,true,970);
        assertFalse(vad.voiced(quiet,120,false,voice));
        assertFalse(vad.sustained());
        voice.input(true,true,-1);
        assertFalse(vad.voiced(quiet,140,false,voice));
        assertTrue(voice.voiced(135,.1));
    }
    @Test void rejectsBroadbandStartupDespiteAWebRtcSpikeButKeepsShortSpeechTails() {
        var v=new VoiceFusion();
        for(int i=0;i<9;i++) {
            v.input(true,true,50);
            assertFalse(v.voiced(280,.23));
        }
        v.input(true,true,910);
        assertTrue(v.voiced(280,.23));
        for(int i=0;i<3;i++) {
            v.input(true,false,40);
            assertTrue(v.voiced(180,.28));
        }
        v.input(true,true,40);
        assertFalse(v.voiced(180,.28));
    }

    @Test void aSteadyNoiseFloorDoesNotMaskStrongSpeechOrLearnFromPlc() {
        var v=new VoiceFusion();
        for(int n=0;n<100;n++) {
            v.input(true,false,20);
            v.voiced(360,.45);
        }
        assertFalse(v.voiced(360,.45));
        var before=new HashMap<String,Long>();
        v.snapshot(before);
        assertTrue(before.get("noiseRejected")>60);
        for(int n=0;n<40;n++) {
            v.input(false,false,0);
            assertFalse(v.voiced(10000,.5));
        }
        var after=new HashMap<String,Long>();
        v.snapshot(after);
        assertEquals(before.get("noiseFloor"),after.get("noiseFloor"));
        v.input(true,true,900);
        assertFalse(v.voiced(45,.1));
        assertTrue(v.voiced(320,.1));
        for(int n=0;n<45;n++) {
            v.input(true,false,0);
            v.voiced(0,0);
        }
        v.input(true,true,970);
        assertTrue(v.voiced(40,.15));
    }
}
