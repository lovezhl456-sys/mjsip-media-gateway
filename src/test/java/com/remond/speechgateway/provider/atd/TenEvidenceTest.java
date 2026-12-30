package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TenEvidenceTest extends OverlapCallFixture {
    private static final String TEXT="周末我打算带上";
    private final AtomicLong nanos=new AtomicLong();
    private final LinkedBlockingQueue<Runnable> callbacks=new LinkedBlockingQueue<>();
    private final Model model=new Model();
    private TenEvidence ten;
    private AtdTurns turns;
    private long end;
    private int commits;
    private boolean rising;

    static final class Model implements LanguageModel {
        volatile String label="unfinished";
        int submitted;
        boolean closed;
        @Override public Call prepare(List<Map<String,String>> messages) {
            submitted++;
            return new Call() {
                @Override public long inputBound() { return 0; }
                @Override public Finish execute(Consumer<String> receive) throws IOException {
                    if (label==null) throw new IOException();
                    receive.accept(label);
                    return Finish.LENGTH;
                }
                @Override public void cancel() {}
                @Override public boolean mayHaveSent() { return true; }
                @Override public Tokens tokens() { return null; }
            };
        }
        @Override public void close() { closed=true; }
    }

    @Override public void recognize(long id,long through,boolean terminal) { if (terminal) end=through; }
    @Override public void resumeRecognition(long id) { events.add("resume"); }
    @Override public void commit(long id,String text,boolean reuse) { commits++;expectedReply=text; }
    @Override public boolean faintSpeechStarting() { return rising; }
    @Override public void waitForUser() { events.add("wait"); }

    private void start(TenEvidence.Mode mode) {
        speaking=false;
        ten=new TenEvidence(mode,model,callbacks::add,this::trace,nanos::get);
        turns=new AtdTurns(this,false,true,true,true,true,AtdTurns.FollowUp.OFF,
                QuestionTiming.OFF,TurnMode.DUAL,ten);
        now=80;
        turns.voice(now);
        tick(turns,320,"taken","turn_start");
        now=600;
        turns.voice(now);
        tick(turns,640,"speak");
        now=760;
        turns.result(owner,1,740,TEXT,false,"unknown");
        now=880;
        turns.result(owner,2,860,TEXT,false,"unknown");
    }
    private void deliver() throws Exception {
        Runnable callback=callbacks.poll(3,TimeUnit.SECONDS);
        assertNotNull(callback);
        callback.run();
    }
    private void finish(String text) {
        tick(turns,960,"turn_end","turn_end");
        assertEquals(960,end);
        turns.result(owner,3,end,text,true,"unknown");
    }

    @AfterEach void cleanup() { if (ten!=null) ten.close(); }

    @Test void unfinishedBuysAtMostOneTickAndReleaseNeedsRealSilence() throws Exception {
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish(TEXT+"。");
        assertEquals(0,commits);
        assertEquals(1,model.submitted);
        assertTrue(events.contains("ten_hold"));
        for (now=980;now<1280;now+=20) turns.inputFrame(now,0);
        assertEquals(0,commits);
        rising=true;
        turns.inputFrame(now,60);
        assertEquals(0,commits);
        rising=false;
        now=1300;
        turns.inputFrame(now,0);
        assertEquals(1,commits);
        assertEquals(1,Collections.frequency(events,"ten_release"));
        tick(turns,1280,"silent");
        assertEquals(1,commits);
    }

    @Test void immediateContinuationReopensEvenWithinOld120msAllowance() throws Exception {
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish(TEXT);
        now=980;
        turns.voice(now);
        assertEquals(0,commits);
        assertTrue(events.containsAll(List.of("ten_resumed","resume")));
        turns.result(owner,4,960,TEXT,true,"unknown");
        assertEquals(0,commits);
        assertTrue(events.contains("stale_final"));
    }

    @Test void shadowNeverBlocks() throws Exception {
        start(TenEvidence.Mode.SHADOW);
        deliver();
        finish(TEXT);
        assertTrue(events.contains("ten_shadow_hold"));
        assertEquals(1,commits);
    }

    @Test void noResultBeforeDeadlineCommitsWithoutWaitingAndLateWorkIsDiscarded() throws Exception {
        start(TenEvidence.Mode.GUARD);
        Runnable callback=callbacks.poll(3,TimeUnit.SECONDS);
        assertNotNull(callback);
        finish(TEXT);
        assertEquals(1,commits);
        callback.run();
        assertTrue(events.contains("ten_pending"));
        assertFalse(events.contains("ten_unfinished"));
    }

    @Test void staleReplyOrDifferentFinalCannotExtend() throws Exception {
        start(TenEvidence.Mode.GUARD);
        nanos.set(300_000_000L);
        deliver();
        assertTrue(events.contains("ten_late"));
        finish(TEXT);
        assertEquals(1,commits);
    }

    @Test void correctedFinalDiscardsTheOldVote() throws Exception {
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish("我已经决定了");
        assertEquals(1,commits);
        assertFalse(events.contains("ten_hold"));
    }

    @Test void realStopAndProtectedIntentsKeepTheirExistingPriority() throws Exception {
        model.label="finished";
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish("请等一下");
        assertTrue(events.contains("wait"));
        assertEquals(0,commits);
    }

    @Test void failedRequestStaysOptional() throws Exception {
        model.label=null;
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish(TEXT);
        assertTrue(events.contains("ten_unavailable"));
        assertEquals(1,commits);
    }

    @Test void waitLabelAloneCannotStallOrCancelAnOtherwiseCompleteTurn() throws Exception {
        model.label="wait";
        start(TenEvidence.Mode.GUARD);
        deliver();
        finish(TEXT);
        assertTrue(events.contains("ten_wait"));
        assertFalse(events.contains("ten_hold"));
        assertFalse(events.contains("wait"));
        assertEquals(1,commits);
    }

    @Test void latestWindowOnlyAndBoundedByTotalQuiet() throws Exception {
        ten=new TenEvidence(TenEvidence.Mode.GUARD,model,callbacks::add,this::trace,nanos::get);
        model.label="finished";
        ten.observe(5,900,920,TEXT,true);
        var old=callbacks.poll(3,TimeUnit.SECONDS);
        assertNotNull(old);
        model.label="unfinished";
        ten.observe(6,2000,2040,"想一想",true);
        old.run();
        deliver();
        assertFalse(events.contains("ten_finished"));
        assertTrue(events.contains("ten_unfinished"));
        assertTrue(ten.hold(6,2000,3400,"想一想",3500,true,false));
        assertFalse(ten.hold(6,2000,3400,"想一想",3600,true,false));
        assertFalse(ten.hold(6,2000,3400,"想一想",3700,true,false));
        ten.close();
        assertTrue(model.closed);
    }

    @Test void requiresPrivateKeyIndependentPortAndDetector(@TempDir Path dir) throws Exception {
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"));
        var key=Files.writeString(dir.resolve("ten.key"),"0".repeat(64)+"\n");
        Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("rw-------"));
        var config=new java.util.HashMap<>(Map.of("MJSIP_ATD_TEN_MODE","shadow","MJSIP_ATD_TEN_DIR",dir.toString()));
        var options=new AtdOptions(19300,19372,false,"",0,true);
        var json=new ObjectMapper();
        ten=AtdComponents.ten(options,TurnMode.DUAL,config,json,callbacks::add,this::trace);
        assertNotNull(ten);
        assertEquals(TenEvidence.Mode.SHADOW,ten.mode());
        assertNull(AtdComponents.ten(options,TurnMode.ASR,config,json,callbacks::add,this::trace));
        for (String port:List.of("19300","19372","19382","777","bad")) {
            config.put("MJSIP_ATD_TEN_PORT",port);
            assertNull(AtdComponents.ten(options,TurnMode.DUAL,config,json,callbacks::add,this::trace));
        }
        config.remove("MJSIP_ATD_TEN_PORT");
        config.put("MJSIP_ATD_SPEAKER_PORT","19384");
        assertNull(AtdComponents.ten(options,TurnMode.DUAL,config,json,callbacks::add,this::trace));
        config.remove("MJSIP_ATD_SPEAKER_PORT");
        Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("rw-r-----"));
        assertNull(AtdComponents.ten(options,TurnMode.DUAL,config,json,callbacks::add,this::trace));
    }

    @Test void legacyAndMissingOrInvalidConfigDoNotEnableTen() {
        var local=new AtdOptions(19300,19372,false,"",0,true);
        var legacy=new AtdOptions(19300,19372,false,"",0,false);
        var config=Map.of("MJSIP_ATD_TEN_MODE","guard","MJSIP_ATD_TEN_DIR","relative");
        for (var input : List.of(local,legacy))
            for (var mode: TurnMode.values()) {
                assertNull(AtdComponents.ten(input,mode,config,new ObjectMapper(),callbacks::add,this::trace));
                assertNull(AtdComponents.ten(input,mode,Map.of(),new ObjectMapper(),callbacks::add,this::trace));
            }
    }
}
