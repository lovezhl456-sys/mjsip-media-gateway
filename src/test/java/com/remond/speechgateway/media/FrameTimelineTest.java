package com.remond.speechgateway.media;

import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FrameTimelineTest {
    @Test void requiresAnExplicitFlagAndAllLocalBindings() {
        Map<String,String> env = new HashMap<>();
        String[] keys={"HTTP_BIND_IP","SIP_BIND_IP","RTP_BIND_IP"};
        for (String name : keys) env.put(name,"127.0.0.1");
        assertFalse(FrameTimeline.selected(env));
        env.put("MJSIP_FRAME_TIMING","on");
        assertTrue(FrameTimeline.selected(env));
        for (String key : keys) {
            env.put(key,"0.0.0.0");
            assertFalse(FrameTimeline.selected(env));
            env.put(key,"127.0.0.1");
        }
    }

    @Test void boundedOutputIdentifiesMissingSamples() throws Exception {
        var trace = new FrameTimeline(1);
        var data = new ByteArrayOutputStream();
        var out = new PrintStream(data);
        trace.offer(1100,FrameTimeline.Step.SEND,47602,65535,4294967295L);
        trace.offer(1110,FrameTimeline.Step.READ,47602,65535,4294967295L);
        trace.writeNext(out,42);
        assertEquals("MEDIA_FRAME 42 1100 SEND 47602 65535 4294967295 1", data.toString().trim());
    }

    @Test void protectionOnlyAppliesToExplicitLoopbackAndActivityIsQuantized() {
        var env = new HashMap<String,String>();
        String[] keys={"HTTP_BIND_IP","SIP_BIND_IP","RTP_BIND_IP"};
        for (String key:keys) env.put(key,"127.0.0.1");
        assertFalse(MediaCoreSession.guardSelected(env));
        env.put("MJSIP_UPLINK_GUARD","on");
        assertTrue(MediaCoreSession.guardSelected(env));
        for (String key:keys) {
            env.put(key,"0.0.0.0");
            assertFalse(MediaCoreSession.guardSelected(env));
            env.put(key,"127.0.0.1");
        }
        var pcm = new byte[320];
        assertEquals(0, FrameTimeline.activity(pcm));
        pcm[0]=1;
        assertEquals(1, FrameTimeline.activity(pcm));
        pcm[1]=(byte)128;
        assertEquals(7,FrameTimeline.activity(pcm));
    }
}
