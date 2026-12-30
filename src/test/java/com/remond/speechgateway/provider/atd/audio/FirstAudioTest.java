package com.remond.speechgateway.provider.atd.audio;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FirstAudioTest {
    private static byte[] ordinary() {
        byte[] pcm=new byte[4800];
        pcm[2401]=4;
        return pcm;
    }

    @Test void onlyOneFrameIsRemovedAndEveryFollowingSampleIsIdentical() {
        var pcm=ordinary();
        for (int i=0;i<960;i+=2) pcm[i]=8;
        var before=pcm.clone();
        int offset=FirstAudio.offset(pcm);
        assertEquals(960,offset);
        assertArrayEquals(before,pcm);
        assertArrayEquals(Arrays.copyOfRange(before,960,pcm.length),Arrays.copyOfRange(pcm,offset,pcm.length));
        assertEquals(0,FirstAudio.offset(new byte[4800]));
    }

    @Test void earlyBreathSilenceBoundaryAndSingleSampleRiseArePreserved() {
        for (int index : new int[]{0,958,960,1438}) {
            var pcm=ordinary();
            pcm[index]=(byte)(index<960 ? 9 : 25);
            assertEquals(0,FirstAudio.offset(pcm));
        }
        var pcm=ordinary();
        pcm[7]=(byte)128;
        assertEquals(0,FirstAudio.offset(pcm));
        assertEquals(0,FirstAudio.offset(new byte[960]));
        assertEquals(0,FirstAudio.offset(new byte[2561]));
        pcm=ordinary();
        pcm[2401]=1;
        assertEquals(0,FirstAudio.offset(pcm));
    }
}
