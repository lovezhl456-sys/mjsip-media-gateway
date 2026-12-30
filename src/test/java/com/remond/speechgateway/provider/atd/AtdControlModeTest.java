package com.remond.speechgateway.provider.atd;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AtdControlModeTest {
    @Test void voiceBindingsDoNotSilentlySwitchModes() {
        var unified=AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","java","MJSIP_ATD_GATEWAY_PORT","8790"));
        assertEquals("ws://127.0.0.1:8790/v1/voice/mjsip.atd?sr=16000",unified.detector().toString());
        assertEquals(8790,unified.gatewayPort());
        assertTrue(unified.voiceGateway());
        assertFalse(unified.localDraftEnabled(Map.of()));
        assertTrue(unified.localDraftEnabled(Map.of("MJSIP_ATD_LOCAL_DRAFT","on")));
        assertFalse(unified.localDraftEnabled(Map.of("MJSIP_ATD_LOCAL_DRAFT","on","MJSIP_ATD_GATEWAY_PROVIDER","openai")));
        var direct=AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","java","MJSIP_ATD_GATEWAY_PORT","8790",
                "MJSIP_ATD_TEST_PIN","a".repeat(64),"MJSIP_ATD_DIRECT_AUDIO","true"));
        assertEquals(19300,direct.detector().getPort());
        assertEquals(8790,direct.gatewayPort());
        assertFalse(direct.voiceGateway());
        assertThrows(IllegalArgumentException.class,()->AtdOptions.local("",Map.of("MJSIP_ATD_GATEWAY_PORT","8790")));
        assertThrows(IllegalArgumentException.class,()->AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","java",
                "MJSIP_ATD_GATEWAY_PORT","8790","MJSIP_ATD_DIRECT_AUDIO","true")));
        assertThrows(IllegalArgumentException.class,()->AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","java",
                "MJSIP_ATD_PROBE_AUDIO_PORT","8790","MJSIP_ATD_TEST_PIN","a".repeat(64))));
    }

    @Test void existingPhoneAndEvaluationDefaultsRemainLegacy() {
        var config=AtdOptions.local("", Map.of());
        assertFalse(config.javaControl());
        assertEquals(9300,config.detector().getPort());
        assertEquals(9372,config.speech().getPort());
        assertFalse(AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","legacy","MJSIP_ATD_DB_URL","present")).javaControl());
    }

    @Test void databaseConfigurationSelectsJavaAndDisablesLegacySocket() {
        for (var env:java.util.List.of(Map.of("MJSIP_ATD_DB_URL",""),Map.of("MJSIP_ATD_CONTROL","java"))) {
            var config=AtdOptions.local("",env);
            assertTrue(config.javaControl());
            assertEquals(19300,config.atdPort());
            assertEquals(19372,config.speechPort());
            assertThrows(IllegalStateException.class,config::speech);
        }
    }

    @Test void invalidModeOrConflictingBillingCannotSilentlyChangeRoutes() {
        assertThrows(IllegalArgumentException.class,()->AtdOptions.local("",Map.of("MJSIP_ATD_CONTROL","automatic")));
        assertThrows(IllegalArgumentException.class,()->AtdOptions.local("",
                Map.of("MJSIP_ATD_CONTROL","java","MJSIP_SPEECH_LIMIT","0.05")));
    }
}
