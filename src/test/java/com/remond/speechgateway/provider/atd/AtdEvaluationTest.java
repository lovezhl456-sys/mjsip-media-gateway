package com.remond.speechgateway.provider.atd;

import static org.junit.jupiter.api.Assertions.*;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;

class AtdEvaluationTest {
    private static String frame(String index,int length) {
        byte[] pcm=new byte[length];
        pcm[0]=(byte)Double.parseDouble(index);
        return "{\"type\":\"input.audio\",\"index\":"+index+",\"pcm\":\""+
                Base64.getEncoder().encodeToString(pcm)+"\"}\n";
    }
    private static BufferedInputStream input(String rows) {
        return new BufferedInputStream(new ByteArrayInputStream(rows.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test void orderedReplayContinuesDuringOutputHandoff() throws Exception {
        StringBuilder frames = new StringBuilder();
        for(int i=0;i<150;i++) frames.append(frame(Integer.toString(i),960));
        var accepted=new AtomicInteger();
        AtdEvaluation.readUplink(input(frames.toString()),packet->{
            int i=accepted.getAndIncrement();
            assertEquals(24000,packet.sampleRate());
            assertEquals((byte)i,packet.pcm16le()[0]);
            return true;
        });
        assertEquals(150,accepted.get());
    }
    @Test void replayContinuesWhileOutputHasAdvancedButTheCallHasNotYetAcknowledged() throws Exception {
        HttpClient http=mock(HttpClient.class);
        var builder=mock(WebSocket.Builder.class);
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any())).thenReturn(builder);
        when(builder.buildAsync(any(),any())).thenReturn(new CompletableFuture<>());
        SpeechBackend.Output out=mock(SpeechBackend.Output.class);
        CountDownLatch switching=new CountDownLatch(1), resume=new CountDownLatch(1);
        when(out.interruptIfCurrent(eq(1L),anyString())).thenAnswer(i->{
            switching.countDown();
            if (!resume.await(3,TimeUnit.SECONDS)) throw new AssertionError("handoff timeout");
            return 2L;
        });
        var config=new AtdOptions(19300,19372,true,"",0.01);
        try(var call=new AtdSpeechCall(config,http,new ObjectMapper(),out)) {
            call.commit(1,"old request",false);
            var changing=CompletableFuture.supplyAsync(()->call.interruptReply("near_request"));
            var packet=new PcmPacket(new byte[960],24000,System.nanoTime());
            try {
                assertTrue(switching.await(3,TimeUnit.SECONDS));
                // 旧入口从播放端读取 2 此时会丢掉同一用户输入，工作台上行必须独立。
                assertFalse(call.offerInput(2,packet));
                AtdEvaluation.readUplink(input(frame("0",960)),call::enqueueInput);
            } finally {
                resume.countDown();
            }
            assertTrue(changing.get(3,TimeUnit.SECONDS));
            assertFalse(call.offerInput(1,packet));
            assertTrue(call.offerInput(2,packet));
            call.discardTelephoneInputBefore(packet.timestampNs()+1);
            assertFalse(call.offerInput(2,packet));
            assertFalse(call.enqueueInput(packet));
        }
    }

    @Test void malformedDuplicateMissingAndRefusedFramesFailClosed() {
        for (String row: new String[]{frame("0",959),frame("1",960),frame("0.0",960),
                frame("0",960)+frame("0",960),frame("0",960).replace("\"index\":0,","")})
            assertThrows(IOException.class,()->AtdEvaluation.readUplink(input(row),packet->true));
        assertThrows(IOException.class,()->AtdEvaluation.readUplink(input(frame("0",960)),packet->false));
    }
}
