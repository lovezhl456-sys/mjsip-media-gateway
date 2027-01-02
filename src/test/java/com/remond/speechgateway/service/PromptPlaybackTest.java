package com.remond.speechgateway.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.operations.TraceHub;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PromptPlaybackTest {
    @Test void prefetchedFramesAreRevocableAndDoNotAdvanceTheResumePoint() {
        var media = mock(MediaSessionPort.class);
        when(media.promptWindowFrames()).thenReturn(6);
        var frames = new ArrayList<Integer>();
        var receipts = new ArrayList<Runnable>();
        when(media.offerPcm(anyLong(), any(byte[].class), any(Runnable.class))).thenAnswer(call -> {
            frames.add((int)call.getArgument(1,byte[].class)[0]);
            receipts.add(call.getArgument(2, Runnable.class));
            return true;
        });
        byte[] prompt = new byte[320*8];
        for (int i=0; i<8; i++) prompt[i*320]=(byte)i;
        var playback = new PromptPlayback("test","tone",prompt, TraceHub.Leg.OFF);
        assertNull(playback.pump(media,1));
        assertEquals(List.of(0,1,2,3,4,5),frames);
        receipts.get(0).run();
        receipts.get(1).run();
        playback.pause(true,2);
        receipts.get(2).run();
        assertNull(playback.pump(media,2));
        assertEquals(40,playback.positionMs());
        playback.pause(false,3);
        assertNull(playback.pump(media,3));
        assertEquals(List.of(2,3,4,5,6,7),frames.subList(6,frames.size()));
        receipts.subList(6,receipts.size()).forEach(Runnable::run);
        assertEquals("completed",playback.pump(media,3));
        assertEquals(160,playback.positionMs());
    }
}
