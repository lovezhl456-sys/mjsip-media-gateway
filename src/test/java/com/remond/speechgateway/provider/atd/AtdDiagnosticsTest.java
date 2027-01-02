package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import com.remond.speechgateway.provider.atd.ack.WaitingCue;
import com.remond.speechgateway.provider.atd.store.StoreException;
import java.net.http.HttpClient;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 从电话构造入口走真实的判轮、播放队列与回执，仅替换网络和外部推理。 */
@Timeout(12)
class AtdDiagnosticsTest {
    @Test void optionalSinkFailureIsCountedWithoutFailingModelOrSession() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(meters);
        try {
            var out = mock(SpeechBackend.TracedOutput.class);
            org.mockito.Mockito.when(out.journal()).thenReturn(CallJournal.inMemory());
            var trace = com.remond.speechgateway.provider.atd.diagnostic.AtdTrace.attach(out);
            trace.policy(() -> { throw new IllegalStateException("hidden"); });
            trace.finish();
            org.assertj.core.api.Assertions.assertThat(meters.get("speech.gateway.diagnostics.missed")
                    .tag("stage", "policy").counter().count()).isEqualTo(1);
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(meters);
            meters.close();
        }
    }

    private static final AtdOptions JAVA=new AtdOptions(19300,19372,true,"",0,true);
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String QUESTION="周末去郊游带什么？";
    private static final String ANSWER="建议带上雨衣。";

    private static final class Phone implements AutoCloseable {
        final CallJournal journal;
        final SpeechBackend.TracedOutput output=mock(SpeechBackend.TracedOutput.class);
        final VoiceChannel speech=mock(VoiceChannel.class);
        final ArrayDeque<Runnable> receipts=new ArrayDeque<>();
        final AtdSpeechCall call;
        Consumer<Map<String,Object>> model;
        Consumer<Runnable> queue;
        Consumer<JsonNode> detector;

        @SuppressWarnings("unchecked")
        Phone(CallJournal journal) throws InterruptedException {
            this.journal=journal;
            when(output.journal()).thenReturn(journal);
            when(output.admitModelAudio(anyLong(),any(),eq(24000),any())).thenCallRealMethod();
            when(output.offerModelAudio(anyLong(),any(),eq(24000),any())).thenAnswer(inv->{
                receipts.add(inv.getArgument(3));
                return true;
            });
            try (var sockets=mockConstruction(AtdSocket.class,(s,c)->detector=(Consumer<JsonNode>)c.arguments()
                    .stream().filter(Consumer.class::isInstance).findFirst().orElseThrow());
                 var components=mockStatic(AtdComponents.class)) {
                components.when(()->AtdComponents.local(any(),any(),eq(""),any(),any(),any())).thenAnswer(inv->{
                    queue=inv.getArgument(3);
                    model=inv.getArgument(4);
                    return speech;
                });
                call=new AtdSpeechCall(JAVA,mock(HttpClient.class),JSON,output);
            }
            detector.accept(JSON.valueToTree(Map.of("type","ready","protocol","atd-detector/1")));
            model.accept(Map.of("type","ready","draft_tts",true));
            sync();
        }

        void sync() throws InterruptedException {
            var done=new CountDownLatch(1);
            queue.accept(done::countDown);
            assertTrue(done.await(2,TimeUnit.SECONDS));
        }

        void ask() throws InterruptedException {
            ask(1,1,0,QUESTION);
        }

        void ask(long turn,long generation,int origin,String question) throws InterruptedException {
            for (int i=1;i<=48;i++) {
                var pcm=new byte[320];
                if (i<=24) for (int j=1;j<pcm.length;j+=2) pcm[j]=2;
                assertTrue(call.offerInput(generation,new PcmPacket(pcm,8000,System.nanoTime()-150_000_000L)));
                if (i%16==0) {
                    String token=i==16?"taken":i==32?"speak":"turn_end";
                    detector.accept(JSON.valueToTree(Map.of("type","tick","token",token,"k",origin/320+i/16-1,
                            "playing",false,"p_eot",.96,"end_ms",origin+20*i)));
                }
                if (i==32) model.accept(Map.of("type","asr.partial","id",turn,"revision",1,
                        "through",origin+640,"text","临时识别草稿"));
            }
            model.accept(Map.of("type","asr.final","id",turn,"revision",2,"through",origin+960,"text",question));
            sync();
            verify(output).transcript(generation,question);
        }

        void answer(boolean silent) throws InterruptedException {
            answer(1,ANSWER,silent);
        }

        void answer(long turn,String text,boolean silent) throws InterruptedException {
            publishAudio(turn,text,silent);
            sync();
        }

        void publishAudio(long turn,String text,boolean silent) {
            model.accept(Map.of("type","reply.first","id",turn));
            model.accept(Map.of("type","reply.segment","id",turn,"text",text));
            model.accept(Map.of("type","reply.done","id",turn,"finish","stop","raw","未授权原文","audit","检查细节"));
            var pcm=new byte[1920];
            if (!silent) for (int i=1;i<pcm.length;i+=2) pcm[i]=6;
            model.accept(Map.of("type","tts.pcm","id",turn,"text",text,"pcm",pcm,"draft_audio","hit"));
        }

        List<JsonNode> events(String kind) {
            var items=JSON.valueToTree(journal.snapshot()).path("events");
            return items.findParents("kind").stream().filter(n->kind.equals(n.path("kind").asText())).toList();
        }

        JsonNode only(String kind) {
            var matches=events(kind);
            assertEquals(1,matches.size(),kind);
            return matches.get(0);
        }

        @Override public void close() { call.close(); }
    }

    // 模型先发布首字，旧的到期任务已经在队列里，排在首字转交播放层之前。
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void readyReplyWinsEvenWhenItsNotificationIsBehindTheCueDeadline() throws Exception {
        checkCueDeadline(false,phone->{
            phone.only("llm_first");
            phone.only("ack_skip");
            assertTrue(phone.receipts.isEmpty());
            assertTrue(phone.events("ack_begin").isEmpty());
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void slowCurrentReplyCanStillUseTheCue() throws Exception {
        checkCueDeadline(true,phone->{
            phone.only("ack_begin");
            assertFalse(phone.receipts.isEmpty());
        });
    }

    @FunctionalInterface private interface CueCheck { void verify(Phone phone) throws Exception; }

    private void checkCueDeadline(boolean awaiting,CueCheck check) throws Exception {
        String key="mjsip.atd.localAck";
        String old=System.setProperty(key,"true");
        var cue=mock(WaitingCue.class);
        when(cue.afterMs()).thenReturn(800);
        when(cue.arm(eq(QUESTION),anyLong(),any(),any())).thenReturn(true);
        try (var provider=mockStatic(WaitingCue.class)) {
            provider.when(()->WaitingCue.local(any(),any(),any())).thenReturn(Optional.of(cue));
            try (var phone=new Phone(CallJournal.inMemory())) {
                when(phone.speech.awaitingText(1,1)).thenReturn(awaiting);
                when(phone.output.interruptIfCurrent(eq(1L),anyString())).thenReturn(2L);
                phone.ask();
                var proposal=ArgumentCaptor.forClass(WaitingCue.Playback.class);
                verify(cue).arm(eq(QUESTION),anyLong(),proposal.capture(),notNull());
                phone.only("ack_query");
                var accepted=new CompletableFuture<Boolean>();
                phone.queue.accept(()->{
                    if (!awaiting) phone.model.accept(Map.of("type","reply.first","id",1L));
                    var pcm=new byte[9600];
                    for (int i=961;i<pcm.length;i+=2) pcm[i]=4;
                    accepted.complete(proposal.getValue().offer(pcm));
                });
                assertEquals(awaiting,accepted.get(2,TimeUnit.SECONDS));
                phone.sync();
                check.verify(phone);
            }
        } finally {
            if (old==null) System.clearProperty(key); else System.setProperty(key,old);
        }
    }

    @Test void hangingUpDuringDrainDoesNotTurnALateFrameIntoAFailedCall() throws Exception {
        var journal=CallJournal.inMemory();
        try (var phone=new Phone(journal)) {
            phone.ask();
            var admitted=new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(inv->{
                if (!admitted.getAndSet(true)) return inv.callRealMethod();
                journal.event("sip_end",0,-1,"",Map.of("reason","bye","answered",true));
                return SpeechBackend.FrameAdmission.CLOSED;
            }).when(phone.output).admitModelAudio(anyLong(),any(),eq(24000),any());
            phone.answer(false);
            assertEquals(1,phone.receipts.size());
            phone.receipts.remove().run();
            phone.sync();
            assertEquals("bye",phone.only("sip_end").path("data").path("reason").asText());
            assertTrue(phone.events("failed").isEmpty());
            assertTrue(phone.events("sentence_sent").isEmpty());
            assertTrue(phone.events("reply_done").isEmpty());
        }
        assertEquals("closed",journal.snapshot().get("status"));
    }

    @Test void livePlaybackFailureIsStillReportedEvenWhenTheCallEndsNext() throws Exception {
        var journal=CallJournal.inMemory();
        try (var phone=new Phone(journal)) {
            phone.ask();
            doReturn(false).when(phone.output).offerModelAudio(anyLong(),any(),eq(24000),any());
            phone.publishAudio(1,ANSWER,false);
            verify(phone.speech,timeout(2000)).close();
            assertEquals("atd_output_rejected",phone.only("failed").path("data").path("reason").asText());
            assertTrue(phone.events("sentence_sent").isEmpty());
            assertTrue(phone.events("first_sent").isEmpty());
        }
    }

    @Test void onlyTheLastReceiptCanRecordTheSentence() throws Exception {
        var journal=CallJournal.inMemory();
        try (var phone=new Phone(journal)) {
            phone.ask();
            phone.answer(false);
            assertEquals(QUESTION,phone.only("commit").path("text").asText());
            var voice=phone.only("last_voice");
            assertTrue(voice.path("data").path("lagMs").asLong()>=150);
            assertTrue(voice.path("data").has("speechEndAt"));
            assertEquals(2,phone.receipts.size());
            assertTrue(phone.events("first_sent").isEmpty());
            assertFalse(journal.snapshot().toString().contains(ANSWER));
            phone.receipts.remove().run();
            phone.sync();
            assertEquals(1,phone.only("first_sent").path("turn").asInt());
            assertTrue(phone.events("sentence_sent").isEmpty());
            phone.receipts.remove().run();
            phone.sync();
            assertEquals(ANSWER,phone.only("sentence_sent").path("text").asText());
            for (var kind:List.of("listen","turn_end","asr_partial","asr_final","llm_first","first_clause",
                    "tts_request","tts_audio","draft_audio_hit","first_content","reply_done","utt_end"))
                assertEquals(1,phone.only(kind).path("turn").asInt(),kind);
            for (var excluded:List.of("临时识别草稿","未授权原文","检查细节"))
                assertFalse(journal.snapshot().toString().contains(excluded));
        }
        assertEquals("closed",journal.snapshot().get("status"));
    }

    @Test void interruptBeforeTheLastReceiptNeverReportsACompleteSentence() throws Exception {
        try (var phone=new Phone(CallJournal.inMemory())) {
            phone.ask();
            phone.answer(false);
            phone.receipts.remove().run();
            phone.sync();
            phone.call.interrupt(2);
            phone.receipts.remove().run();
            phone.sync();
            phone.only("queue_cleared");
            phone.only("first_content");
            assertTrue(phone.events("sentence_sent").isEmpty());
            assertTrue(phone.events("reply_done").isEmpty());
            assertFalse(phone.journal.snapshot().toString().contains(ANSWER));
        }
    }

    @Test void previewAndModelDetailsKeepTheirOwnClocksWithoutRawFields() throws Exception {
        try (var phone=new Phone(CallJournal.inMemory())) {
            phone.ask();
            phone.model.accept(Map.of("type","draft.audio","id",1,"reason","ready","timing",
                    Map.of("decision_at_us",5200,"queued_at_us",1700,"finished_at_us",4900)));
            phone.model.accept(Map.of("type","model.timing","id",1,"timing",
                    Map.of("warm",0,"draft",1,"queue_us",100,"http_at_us",170,"first_at_us",720)));
            phone.model.accept(Map.of("type","usage","id",1,"draft",true,"confirmed",false,
                    "usd",0.12,"input",0,"output",0,"raw","未授权字段"));
            phone.model.accept(Map.of("type","draft.audio","id",1,"reason","ready","timing",
                    Map.of("decision_at_us",500,"secret","未授权字段")));
            phone.model.accept(Map.of("type","model.timing","id",1,"timing",
                    Map.of("draft",1,"queue_us",120,"warm",0,"secret","未授权字段")));
            phone.sync();
            assertEquals(1700,phone.only("preview").at("/data/queued_at_us").asInt());
            assertEquals(720,phone.only("model_timing").at("/data/first_at_us").asInt());
            assertFalse(phone.only("usage").at("/data/confirmed").asBoolean(true));
            assertEquals(.12,phone.only("usage").at("/data/usd").asDouble());
            assertFalse(phone.journal.snapshot().toString().contains("未授权字段"));
        }
    }

    @Test void lateTextPcmAndReceiptCannotReplaceTheInterveningAnswer() throws Exception {
        try (var phone=new Phone(CallJournal.inMemory())) {
            phone.ask();
            phone.answer(false);
            phone.receipts.remove().run();
            phone.sync();
            Runnable delayed=phone.receipts.remove();
            phone.call.interrupt(2);
            phone.sync();
            phone.ask(2,2,960,"改去室内，带什么合适？");
            phone.answer(2,"带一件薄外套。",false);
            assertEquals(2,phone.receipts.size());
            phone.receipts.remove().run();
            phone.sync();
            delayed.run();
            phone.answer(1,"这是被取消的上一代。",false);
            assertEquals(1,phone.receipts.size());
            assertTrue(phone.events("sentence_sent").isEmpty());
            phone.receipts.remove().run();
            phone.sync();
            assertEquals(2,phone.only("reply_done").path("turn").asInt());
            assertEquals("带一件薄外套。",phone.only("sentence_sent").path("text").asText());
            assertEquals(2,phone.events("commit").size());
            assertEquals(2,phone.events("first_content").size());
            assertFalse(phone.journal.snapshot().toString().contains("被取消的上一代"));
            verify(phone.output,times(2)).offerModelAudio(eq(2L),any(),eq(24000),any());
        }
    }

    private void afterCueOnset(CueCheck check) throws Exception {
        checkCueDeadline(true,phone->{
            for (int i=0;i<2;i++) {
                phone.receipts.remove().run();
                phone.sync();
            }
            phone.only("ack_sent");
            check.verify(phone);
        });
    }

    private static void finishCue(Phone phone) throws Exception {
        for (int i=2;i<10;i++) {
            phone.receipts.remove().run();
            phone.sync();
        }
        assertTrue(phone.receipts.isEmpty());
        phone.only("ack_end");
        verify(phone.speech).delivery(1,false);
        verify(phone.speech,never()).delivery(1,true);
        assertTrue(phone.events("first_content").isEmpty());
        assertTrue(phone.events("reply_done").isEmpty());
        assertTrue(phone.events("sentence_sent").isEmpty());
    }

    private void duringEmptyPrompt(CueCheck check) throws Exception {
        afterCueOnset(phone->{
            phone.model.accept(Map.of("type","reply.done","finish","empty","id",1));
            phone.sync();
            phone.only("empty");
            verify(phone.speech).delivery(1,false);
            check.verify(phone);
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void firstSilentReceiptDoesNotStartAStatementAfterTheModelHasFailed() throws Exception {
        checkCueDeadline(true,phone->{
            phone.receipts.remove().run();
            phone.sync();
            phone.only("ack_sent");
            phone.model.accept(Map.of("type","reply.done","finish","empty","id",1));
            phone.sync();
            verify(phone.output).interruptIfCurrent(eq(1L),anyString());
            while (!phone.receipts.isEmpty()) phone.receipts.remove().run();
            phone.sync();
            phone.only("empty");
            assertTrue(phone.events("ack_end").isEmpty());
            verify(phone.speech).delivery(1,false);
            verify(phone.speech,never()).delivery(1,true);
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void emptyBeforeAnyPromptReceiptStillDropsTheUnsentAudio() throws Exception {
        checkCueDeadline(true,phone->{
            phone.model.accept(Map.of("type","reply.done","finish","empty","id",1));
            phone.sync();
            verify(phone.output).interruptIfCurrent(eq(1L),anyString());
            while (!phone.receipts.isEmpty()) phone.receipts.remove().run();
            phone.sync();
            phone.only("empty");
            assertTrue(phone.events("ack_sent").isEmpty());
            verify(phone.speech).delivery(1,false);
            verify(phone.speech,never()).delivery(1,true);
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void emptyResultDuringPromptKeepsItsNaturalEndingWithoutCreditingAnAnswer() throws Exception {
        duringEmptyPrompt(phone->{
            verify(phone.output,never()).interruptIfCurrent(anyLong(),anyString());
            verify(phone.speech,never()).retire(1);
            phone.publishAudio(1,"过期回复不可以复活。",false);
            phone.sync();
            finishCue(phone);
            phone.only("recovery_needed");
            verify(phone.speech).retire(1);
            phone.ask(2,1,960,"那雨天出门呢？");
            phone.answer(2,"记得带伞。",false);
            for (int i=0;i<2;i++) {
                phone.receipts.remove().run();
                phone.sync();
            }
            assertEquals("记得带伞。",phone.only("sentence_sent").path("text").asText());
            verify(phone.speech).delivery(2,true);
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void newGenerationCanCancelTheRemainderAfterAnEmptyResult() throws Exception {
        duringEmptyPrompt(phone->{
            phone.call.interrupt(2);
            phone.sync();
            while (!phone.receipts.isEmpty()) phone.receipts.remove().run();
            phone.sync();
            assertTrue(phone.events("ack_end").isEmpty());
            assertTrue(phone.events("reply_done").isEmpty());
            verify(phone.speech).cancel(1,false);
            verify(phone.speech,never()).delivery(1,true);
            phone.ask(2,2,960,"换个话题，怎样选笔？");
        });
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void missingFirstAudioAlsoPreservesTheCueAlreadyBeingHeard() throws Exception {
        for (boolean silent:List.of(true,false)) {
            afterCueOnset(phone->{
                if (silent) phone.answer(true);
                else {
                    phone.model.accept(Map.of("type","reply.segment","id",1,"text",ANSWER));
                    phone.model.accept(Map.of("type","tts.failed","id",1,"text",ANSWER));
                    phone.sync();
                }
                phone.only("synthesis_failed");
                verify(phone.output,never()).interruptIfCurrent(anyLong(),anyString());
                verify(phone.speech).delivery(1,false);
                phone.answer(false);
                finishCue(phone);
                verify(phone.speech).cancel(1,false);
                phone.ask(2,1,960,"那第二天怎么办？");
            });
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void terminalNoticePreemptsEvenTheRemainderOfAStartedCue() throws Exception {
        duringEmptyPrompt(phone->{
            phone.model.accept(Map.of("type","call.failed","id",1,"reason","atd_model_unavailable"));
            phone.sync();
            verify(phone.output).interruptIfCurrent(1L,"service unavailable");
            while (!phone.receipts.isEmpty()) phone.receipts.remove().run();
            phone.sync();
            phone.only("notice_requested");
            assertTrue(phone.events("ack_end").isEmpty());
            assertTrue(phone.events("reply_done").isEmpty());
            verify(phone.speech,never()).delivery(1,true);
        });
    }

    @Test void emptyOrSilentAnswerIsDistinctFromPlaybackAndRemainsRecoverable() throws Exception {
        for (boolean silent:List.of(true,false)) try (var phone=new Phone(CallJournal.inMemory())) {
            phone.ask();
            if (silent) phone.answer(true);
            else phone.model.accept(Map.of("type","reply.done","finish","empty","id",1));
            phone.sync();
            phone.only(silent?"silent":"empty");
            phone.only(silent?"synthesis_failed":"recovery_needed");
            verify(phone.speech).delivery(1,false);
            assertTrue(phone.receipts.isEmpty());
            assertTrue(phone.events("first_content").isEmpty());
            assertEquals("live",phone.journal.snapshot().get("status"));
        }
    }

    @Test void setupFailureAlwaysClosesTheSameJournalWithoutRawErrors() {
        for (var error:List.of(new StoreException(StoreException.Reason.CONFIGURATION),
                new IllegalArgumentException("配置原文"))) {
            var output=mock(SpeechBackend.TracedOutput.class);
            var journal=CallJournal.inMemory();
            when(output.journal()).thenReturn(journal);
            try (var components=mockStatic(AtdComponents.class)) {
                components.when(()->AtdComponents.local(any(),any(),any(),any(),any(),any())).thenThrow(error);
                if (error instanceof StoreException) new AtdSpeechCall(JAVA,mock(HttpClient.class),JSON,output).close();
                else assertThrows(IllegalArgumentException.class,()->new AtdSpeechCall(JAVA,mock(HttpClient.class),JSON,output));
            }
            assertEquals("failed",journal.snapshot().get("status"));
            assertEquals(List.of("failed","close"),JSON.valueToTree(journal.snapshot()).findValuesAsText("kind"));
            assertFalse(journal.snapshot().toString().contains("配置原文"));
        }
    }

    @Test void injectedProbeAndLegacyNeverAttachToTheDailyRecord() {
        var output=mock(SpeechBackend.TracedOutput.class);
        try (var sockets=mockConstruction(AtdSocket.class); var components=mockStatic(AtdComponents.class)) {
            components.when(()->AtdComponents.local(any(),any(),any(),any(),any())).thenReturn(mock(VoiceChannel.class));
            new AtdSpeechCall(JAVA,mock(HttpClient.class),JSON,output,new AtdObserver(){}).close();
            var legacy=new AtdOptions(19300,19372,true,"",0,false);
            new AtdSpeechCall(legacy,mock(HttpClient.class),JSON,output).close();
        }
        verify(output,never()).journal();
    }

    @Test void absentOrUnavailableJournalUsesUninstrumentedAssembly() {
        var output=mock(SpeechBackend.TracedOutput.class);
        when(output.journal()).thenReturn(null).thenThrow(new IllegalStateException());
        var channel=mock(VoiceChannel.class);
        try (var sockets=mockConstruction(AtdSocket.class); var components=mockStatic(AtdComponents.class)) {
            components.when(()->AtdComponents.local(any(),any(),any(),any(),any())).thenReturn(channel);
            for (int i=0;i<2;i++) new AtdSpeechCall(JAVA,mock(HttpClient.class),JSON,output).close();
            verify(channel,times(2)).close();
        }
    }

    @Test void aDiagnosticFaultCannotDisableTheCallOrItsReceipts() throws Exception {
        var journal=mock(CallJournal.class);
        when(journal.enabled()).thenReturn(true);
        doThrow(new IllegalStateException()).when(journal).event(any(),anyLong(),anyLong(),any(),anyMap());
        doThrow(new IllegalStateException()).when(journal).finish(any());
        try (var phone=new Phone(journal)) {
            phone.ask();
            phone.answer(false);
            assertEquals(2,phone.receipts.size());
            phone.receipts.forEach(Runnable::run);
            phone.sync();
            verify(phone.speech).delivery(1,true);
            verify(phone.speech).retire(1);
        }
    }
}
