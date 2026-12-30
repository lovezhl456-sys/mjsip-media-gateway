package com.remond.speechgateway.provider.atd;

import org.junit.jupiter.api.Test;
import static com.remond.speechgateway.provider.atd.DetectorProgress.Step.*;
import static org.junit.jupiter.api.Assertions.*;

class DetectorProgressTest {
    private final DetectorProgress branch=new DetectorProgress();

    @Test void onlyConfirmedFirstInferenceMayCatchUp() {
        assertEquals(CONTINUE,branch.frame(1280,0,false));
        assertEquals(DETACH,branch.frame(1300,0,false));
        assertEquals(DETACH,branch.frame(1620,320,true));
        assertFalse(branch.warming());
    }

    @Test void laggingStartupLabelsNeverTriggerActions() {
        assertEquals(WARMING,branch.frame(1300,0,true));
        assertFalse(branch.recent(1660,320));
        assertEquals(CONTINUE,branch.frame(1680,320,true));
        assertFalse(branch.recent(1700,640));
        assertFalse(branch.recent(1740,960));
        assertTrue(branch.recent(1760,1280));
        assertFalse(branch.warming());
        assertEquals(CONTINUE,branch.frame(2560,1280,true));
        assertEquals(DETACH,branch.frame(2580,1280,true));
    }

    @Test void evenValidatedDetectorHasABoundedStartup() {
        assertEquals(WARMING,branch.frame(1300,0,true));
        assertEquals(CONTINUE,branch.frame(3200,0,true));
        assertEquals(DETACH,branch.frame(3220,0,true));
    }
}
