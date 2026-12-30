package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class PlaybackEvidenceTest {
    @Test void fillerAndQuietFramesAreNotCountedAsInformation() {
        var e=new PlaybackEvidence();
        byte[] soft={71,1};
        byte[] loud={72,1};
        assertTrue(e.clause());
        assertFalse(e.clause());
        assertTrue(e.frame());
        assertFalse(e.frame());
        for (var text:new String[]{"嗯。","Okay,","Sure!","请稍等。","One moment.","  "})
            assertFalse(e.audible(PlaybackEvidence.meaningful(text),loud));
        assertFalse(e.audible(true,soft));
        assertTrue(e.audible(PlaybackEvidence.meaningful("4"),loud));
        assertFalse(e.audible(true,loud));
        assertTrue(PlaybackEvidence.meaningful("Sure, take it to the police."));
    }

    @Test void negativePeakAndNewReplyAreIndependent() {
        var e=new PlaybackEvidence();
        assertTrue(e.audible(true,new byte[]{-72,-2}));
        assertFalse(e.audible(true,new byte[]{0,-128}));
        assertTrue(new PlaybackEvidence().audible(true,new byte[]{0,-128}));
    }
}
