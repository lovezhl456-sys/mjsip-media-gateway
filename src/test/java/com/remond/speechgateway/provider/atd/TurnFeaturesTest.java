package com.remond.speechgateway.provider.atd;

import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TurnFeaturesTest {
    private AtdOptions settings(boolean java, boolean prefetch){
        return new AtdOptions(19300,19372,prefetch,"",0,java);
    }

    @Test void effectiveModeAndMissingCue() {
        var p=TurnFeatures.resolve(settings(true,true),"experience",key->true,key->true,false);
        assertEquals(12,p.enabled().size());
        var cue=p.features().stream().filter(f->f.name().equals("localAck")).findFirst().orElseThrow();
        assertTrue(cue.requested());
        assertEquals("cue_unavailable",cue.reason());
        assertFalse(cue.active());
        assertEquals(13,TurnFeatures.resolve(settings(true,true),"experience",key->true,key->true,true).enabled().size());
    }

    @Test void preparationNeedsAnEarlyQuestionButFollowupFocusDoesNot() {
        var enabled=Set.of("firstQuestion","focusAfterAudio");
        var p=TurnFeatures.resolve(settings(true,true),"experience",enabled::contains,
                key->!key.equals("MJSIP_ATD_EARLY_QUESTION"),true);
        assertEquals(Set.of("focusAfterAudio"),Set.copyOf(p.enabled()));
        assertTrue(p.features().stream().anyMatch(f->f.name().equals("firstQuestion") && f.reason().equals("early_off")));
        var normal=TurnFeatures.resolve(settings(true,true),"experience",key->false,key->true,true);
        assertTrue(normal.features().stream().noneMatch(f->enabled.contains(f.name())));
    }

    @Test void disabledDependenciesNeverAppearEffective() {
        var p=TurnFeatures.resolve(settings(true,false),"experience",key->true,key->true,true);
        assertEquals(Set.of("trimFirst","localAck","responsivePause","bargeGuard","contextFocus","idleCatchUp"),Set.copyOf(p.enabled()));
        var q=TurnFeatures.resolve(settings(false,true),"unknown-private-value",key->true,key->true,false);
        assertEquals("custom",q.policy());
        assertFalse(q.enabled().contains("previewHead"));
        assertFalse(q.enabled().contains("contextFocus"));
        assertFalse(q.enabled().contains("idleCatchUp"));
        var r=TurnFeatures.resolve(settings(true,true),"standard",key->false,key->true,false);
        assertTrue(r.enabled().isEmpty());
        var s=TurnFeatures.resolve(settings(true,true),"experience",Set.of("bargeGuard","dynamicEnd","previewHead")::contains,
                key->!key.equals("MJSIP_ATD_DRAFT_TTS"),true);
        assertTrue(s.enabled().isEmpty());
    }
}
