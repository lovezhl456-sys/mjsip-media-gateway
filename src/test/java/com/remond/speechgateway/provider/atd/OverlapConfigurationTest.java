package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverlapConfigurationTest {
    // 仅核对真实电话入口向本通注入的策略。网络、存储和模型都不启动。
    @Test void javaCallReadsSeparatePauseFlagsAndLegacyKeepsItsOwnPolicy() {
        List<AtdTurns.FollowUp> policies=new ArrayList<>();
        List<QuestionTiming> timing=new ArrayList<>();
        try (var sockets=mockConstruction(AtdSocket.class);
             var components=mockStatic(AtdComponents.class);
             var turns=mockConstruction(AtdTurns.class,(mock,context)->{
                 for (var arg:context.arguments()) {
                     if (arg instanceof AtdTurns.FollowUp f) policies.add(f);
                     if (arg instanceof QuestionTiming t) timing.add(t);
                 }
             })) {
            var speech=mock(VoiceChannel.class);
            components.when(()->AtdComponents.local(any(),any(),any(),any(),any())).thenReturn(speech);
            for (boolean javaControl:List.of(true,false)) {
                var options=new AtdOptions(19300,19372,true,"",0,javaControl);
                try (var call=new AtdSpeechCall(options,mock(HttpClient.class),new ObjectMapper(),
                        mock(SpeechBackend.Output.class),new AtdSpeechCall.Monitor(){})) {
                    assertEquals(1,policies.size());
                    var policy=policies.remove(0);
                    var intent=timing.remove(0);
                    assertFalse(policy.localDraft());
                    assertEquals(javaControl && Boolean.getBoolean("mjsip.atd.firstQuestion"),intent.firstQuestion());
                    assertEquals(javaControl && Boolean.getBoolean("mjsip.atd.measuredEnd"),intent.measuredEnd());
                    assertEquals(Boolean.getBoolean("mjsip.atd.earlyPause"),policy.earlyPause());
                    assertEquals(javaControl && Boolean.getBoolean("mjsip.atd.responsivePause"),policy.responsivePause());
                }
            }
        }
    }
}
