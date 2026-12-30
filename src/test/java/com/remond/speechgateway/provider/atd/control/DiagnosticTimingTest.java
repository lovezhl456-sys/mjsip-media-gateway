package com.remond.speechgateway.provider.atd.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.inference.AcousticInference;
import com.remond.speechgateway.provider.atd.store.ModelProfile;
import com.remond.speechgateway.provider.atd.store.Reservation;
import com.remond.speechgateway.provider.atd.store.Usage;
import com.remond.speechgateway.provider.atd.store.VoiceStore;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 同一转写、模型流和账单，开关观测不新增请求、不改变测试绑定和结算。 */
@Timeout(12)
class DiagnosticTimingTest {
    private static final ModelProfile PROFILE=new ModelProfile("phone",1,
            URI.create("http://127.0.0.1:19400/chat/completions"),"fixture","",2000,128,
            BigDecimal.ONE,BigDecimal.ONE,BigDecimal.TEN,BigDecimal.ZERO,false);
    private static final String QUESTION="去郊游应该带什么？";
    private static final String SENTENCE="郊游记得带饮用水。";
    private final LinkedBlockingQueue<Runnable> loop=new LinkedBlockingQueue<>();
    private final List<Map<String,Object>> events=new ArrayList<>();

    private Map<String,Object> await(String name) throws InterruptedException {
        while (true) {
            for (var event:events) if (name.equals(event.get("type"))) return event;
            var task=loop.poll(2,TimeUnit.SECONDS);
            assertNotNull(task,name);
            task.run();
        }
    }

    @Test void meteredDraftAndInferenceRemainSingleRequests() throws Exception {
        for (var enabled:List.of(false,true)) {
            events.clear();
            loop.clear();
            var journal=CallJournal.inMemory();
            var out=mock(SpeechBackend.TracedOutput.class);
            when(out.journal()).thenReturn(enabled?journal:CallJournal.disabled());
            var trace=AtdTrace.attach(out);
            var model=mock(LanguageModel.class);
            var request=mock(LanguageModel.Call.class);
            var acoustic=mock(AcousticInference.class);
            var store=mock(VoiceStore.class);
            when(store.load()).thenReturn(PROFILE);
            when(store.reserve(eq(PROFILE),anyString(),anyString(),eq(64L))).thenAnswer(i->
                    new Reservation(PROFILE.name(),i.getArgument(1),i.getArgument(2),BigDecimal.ONE));
            when(model.prepare(anyList())).thenReturn(request);
            when(request.inputBound()).thenReturn(64L);
            when(request.mayHaveSent()).thenReturn(true);
            when(request.tokens()).thenReturn(new LanguageModel.Tokens(20,3));
            when(request.execute(any())).thenAnswer(i->{
                Consumer<String> sink=i.getArgument(0);
                sink.accept(SENTENCE);
                return LanguageModel.Finish.STOP;
            });
            when(acoustic.recognize(any(),eq(false))).thenReturn(QUESTION);
            when(acoustic.synthesize(any(),any(),anyDouble())).thenReturn(new byte[]{1,2});
            try (var call=new JavaSpeechController(acoustic,store,p->model,loop::add,events::add,trace)) {
                call.open(new VoiceChannel.Settings("请用中文回答。","",0,true,true,true,true,true,false,false,false,false));
                await("ready");
                call.listen(1,0,false,false);
                var pcm=new byte[640];
                for (int j=1;j<pcm.length;j+=2) pcm[j]=4;
                for (int i=0;i<15;i++) call.input(pcm);
                call.recognize(1,300,true);
                assertEquals(QUESTION,await("asr.final").get("text"));
                Map<String,Object> input=Map.of("text",QUESTION,"context_version",1L);
                call.reply(VoiceChannel.Action.PREPARE,1,1,0,input);
                var usage=await("usage");
                assertEquals(20L,usage.get("input"));
                assertEquals(1L,usage.get("requestNo"));
                call.reply(VoiceChannel.Action.COMMIT,1,1,300,input);
                await("draft.reuse");
                String text=(String)await("reply.segment").get("text");
                assertEquals(SENTENCE,text);
                call.synthesize(1,text);
                var pcmEvent=await("tts.pcm");
                assertTrue(List.of("hit","join").contains(pcmEvent.get("draft_audio")));
                await("reply.done");
                verify(store).reserve(eq(PROFILE),enabled?eq(journal.snapshot().get("ledgerId").toString()):anyString(),
                        anyString(),eq(64L));
                verify(store).settle(any(),eq(Usage.actual(20,3)));
                verify(request).execute(any());
                verify(model,times(enabled?1:0)).enableTiming();
                verify(acoustic).recognize(any(),eq(false));
                verify(acoustic).synthesize(eq(SENTENCE),any(),anyDouble());
                var points=new ObjectMapper().valueToTree(journal.snapshot()).path("events");
                if (!enabled) {
                    assertTrue(points.isEmpty());
                    assertTrue(events.stream().noneMatch(e->List.of("model.timing","draft.audio").contains(e.get("type"))));
                    continue;
                }
                assertEquals("fixture",journal.snapshot().get("model"));
                var requestPoint=points.get(1).path("data");
                for (String name:List.of("requestNo","generation","contextVersion")) {
                    assertEquals(1L,requestPoint.path(name).asLong(),name);
                }
                assertNotEquals(journal.id(),journal.snapshot().get("ledgerId"));
                assertEquals(List.of("asr_timing","model_request","tts_timing"),points.findValuesAsText("kind"));
                for (var i:List.of(0,2)) {
                    var data=points.path(i).path("data");
                    assertEquals(i==0?"final":"preview",data.path("phase").asText());
                    long us=data.path("queue_us").asLong()+data.path("run_us").asLong()+data.path("return_us").asLong();
                    assertTrue(data.path("total_us").asLong()>=us);
                }
                assertTrue(((Map<?,?>)await("model.timing").get("timing")).containsKey("first_at_us"));
                assertTrue(((Map<?,?>)await("draft.audio").get("timing")).containsKey("decision_at_us"));
            }
        }
    }
}
