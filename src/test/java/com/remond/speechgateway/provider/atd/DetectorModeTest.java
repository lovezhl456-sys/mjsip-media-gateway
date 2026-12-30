package com.remond.speechgateway.provider.atd;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DetectorModeTest {
    @Test void onlyAcceptCurrentManagedReadyFile(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var file=root.resolve("atd-ready");
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective(file.toString(),0));
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective("",0));
        java.nio.file.Files.writeString(file,"ready");
        long time=java.nio.file.Files.getLastModifiedTime(file).toMillis();
        assertEquals(TurnMode.DUAL,TurnMode.DUAL.effective(file.toString(),time+500));
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective(file.toString(),time+8001));
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective(file.toString(),time-100));
        assertEquals(TurnMode.DUAL,TurnMode.DUAL.effective(null,time));
        var link=java.nio.file.Files.createSymbolicLink(root.resolve("shortcut"),file);
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective(link.toString(),time));
        java.nio.file.Files.writeString(file,"error");
        assertEquals(TurnMode.ASR,TurnMode.DUAL.effective(file.toString(),time+100));
        assertEquals(TurnMode.REQUIRED,TurnMode.REQUIRED.effective(file.toString(),time));
    }

    @Test void keepStrictLegacyAndRequireExplicitMode() {
        assertEquals(TurnMode.REQUIRED,TurnMode.resolve(true,Map.of(),false));
        assertEquals(TurnMode.REQUIRED,TurnMode.resolve(false,Map.of("MJSIP_ATD_TURN_MODE","asr"),true));
        assertEquals(TurnMode.DUAL,TurnMode.resolve(true,Map.of(),true));
        assertEquals(TurnMode.DUAL,TurnMode.resolve(true,Map.of("MJSIP_ATD_TURN_MODE","dual"),false));
        assertEquals(TurnMode.ASR,TurnMode.resolve(true,Map.of("MJSIP_ATD_TURN_MODE","asr"),true));
        assertEquals(TurnMode.REQUIRED,TurnMode.resolve(true,Map.of("MJSIP_ATD_TURN_MODE","required"),true));
        assertThrows(IllegalArgumentException.class,()->TurnMode.resolve(true,Map.of("MJSIP_ATD_TURN_MODE",""),true));
    }
}
