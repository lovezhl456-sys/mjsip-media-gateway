package com.remond.speechgateway.provider.atd.control;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static com.remond.speechgateway.provider.atd.control.PreviewHeadFixture.*;
import static com.remond.speechgateway.provider.atd.control.InferenceScheduler.Stage.PARTIAL;
import static com.remond.speechgateway.provider.atd.control.InferenceScheduler.Stage.FINAL;
import static com.remond.speechgateway.llm.LanguageModel.Finish.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ReplyControllerTest {
    @Test void whitespaceInADraftOrAuthorizedStreamCannotSignalTheFirstText() {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(NORMAL);
            f.stream.delta("\n ");
            f.commit(NORMAL);
            f.stream.delta(" \t");
            assertTrue(f.controller.awaitingText(1,1));
            assertTrue(f.events.stream().noneMatch(e->List.of("draft.first","reply.first").contains(e.get("type"))));
            f.stream.delta("先");
            f.stream.delta("说用途。");
            assertFalse(f.controller.awaitingText(1,1));
            assertEquals(1,f.events.stream().filter(e->"reply.first".equals(e.get("type"))).count());
            f.stream.finish(STOP);
            assertEquals("先说用途。",String.join("",f.segments()).strip());
        }
    }

    @Test void onlyTheAuthorizedCurrentGenerationMayBorrowPlaybackBeforeItsFirstText() {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(NORMAL);
            assertFalse(f.controller.awaitingText(1,1));
            f.commit(NORMAL);
            assertTrue(f.controller.awaitingText(1,1));
            assertFalse(f.controller.awaitingText(1,2));
            assertFalse(f.controller.awaitingText(2,1));
            f.stream.delta("可");
            assertFalse(f.controller.awaitingText(1,1));
            f.controller.cancel(1,false);
            assertFalse(f.controller.awaitingText(1,1));
        }
    }

    @Test void commitBeforeFirstBoundaryKeepsExistingHeadPrivateUntilExactMatch() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(FOLLOWUP);
            f.stream.delta("先把");
            f.commit(FOLLOWUP);
            f.stream.delta(PREFIX.substring(2));
            f.step();
            assertEquals(List.of(FIRST),f.syntheses);
            assertTrue(f.segments().isEmpty());
            assertThrows(IllegalArgumentException.class,()->f.controller.audio(1,FIRST));
            assertEquals(0,f.delivered);
            f.stream.delta(REST);
            f.stream.finish(STOP);
            assertEquals(PREFIX+REST,String.join("",f.segments()));
            assertThrows(IllegalArgumentException.class,()->f.controller.audio(1,FIRST+"。"));
            f.requestAudio();
            assertEquals("hit",f.event("tts.pcm").get("draft_audio"));
            assertEquals(1,f.syntheses.size());
            assertEquals(1,f.requests);
        }
    }

    @Test void aSpokenLengthRangePreservesTheOriginalAuthorizationAndReceipt() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            String raw="可选择 16–35mm 的变焦镜头。";
            f.commit(NORMAL);
            f.stream.delta(raw);
            assertEquals(List.of(raw),f.segments());
            assertThrows(IllegalArgumentException.class,()->f.controller.audio(1,"可选择 16到35毫米 的变焦镜头。"));
            f.requestAudio();
            f.step();
            assertEquals(List.of("可选择 16到35毫米 的变焦镜头。"),f.syntheses);
            assertEquals(List.of(raw),f.segments());
            assertTrue(f.delivered>0);
        }
    }

    @Test void ordinaryFirstSegmentCanFinishBetweenPublicationAndPlaybackRequest() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(NORMAL);
            f.commit(NORMAL);
            f.stream.delta("带上雨伞。再带一件外套。");
            f.step();
            assertEquals(List.of("带上雨伞。"),f.syntheses);
            assertEquals(0,f.delivered);
            f.requestAudio();
            assertEquals("hit",f.event("tts.pcm").get("draft_audio"));
            f.controller.audio(1,"再带一件外套。");
            f.step();
            assertEquals(f.segments(),f.syntheses);
        }
    }

    @Test void directAndReplacedRequestsDoNotAcquireDraftPrivileges() throws Exception {
        for (boolean replacing:List.of(true,false)) try (var f=new PreviewHeadFixture(true,true)) {
            if (replacing) f.prepare(FOLLOWUP);
            f.commit(NORMAL);
            f.stream.delta("带上雨伞。");
            f.requestAudio();
            f.step();
            assertEquals("",f.event("tts.pcm").get("draft_audio"));
            assertEquals(List.of("带上雨伞。"),f.syntheses);
        }
    }

    @Test void noImplicitSplitOrPreviewWhenEitherSwitchIsOff() throws Exception {
        for (boolean enabled:List.of(false,true)) try (var f=new PreviewHeadFixture(enabled,!enabled)) {
            f.prepare(NORMAL);
            f.commit(NORMAL);
            f.stream.delta(PREFIX);
            assertTrue(f.segments().isEmpty());
            f.stream.delta(REST);
            assertEquals(List.of(PREFIX+REST),f.segments());
            f.requestAudio();
            f.step();
            assertEquals("",f.event("tts.pcm").get("draft_audio"));
            assertEquals(f.segments(),f.syntheses);
        }
    }

    @Test void noPreviewForProtectedTextOrUnfinishedOutput() throws Exception {
        for (String line:List.of("书桌高75厘米合适。","请核对门牌地址。","先带上外套")) {
            try (var f=new PreviewHeadFixture(true,true)) {
                f.prepare(NORMAL);
                f.commit(NORMAL);
                f.stream.delta(line);
                f.stream.finish(STOP);
                f.requestAudio();
                f.step();
                assertEquals("",f.event("tts.pcm").get("draft_audio"));
                assertEquals(List.of(line),f.syntheses);
            }
        }
    }

    @Test void tentativeAsciiBoundaryCannotReplaceTheFinalText() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(NORMAL);
            f.commit(NORMAL);
            f.stream.delta("先带外套,");
            f.step();
            assertTrue(f.segments().isEmpty());
            f.stream.delta("再带手套。");
            f.requestAudio();
            f.step();
            assertEquals(List.of("先带外套,再带手套。"),f.segments());
            assertEquals("miss",f.event("tts.pcm").get("draft_audio"));
            assertArrayEquals(new byte[]{2,1},(byte[])f.event("tts.pcm").get("pcm"));
        }
    }

    @Test void cancellationAndLengthStopNeverReleaseAProvisionalPrefix() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(FOLLOWUP);
            f.commit(FOLLOWUP);
            f.stream.delta(PREFIX);
            f.controller.cancel(1,false);
            f.step();
            f.stream.delta(REST);
            f.controller.audio(1,FIRST);
            assertTrue(f.segments().isEmpty());
            assertEquals(0,f.delivered);
        }
        try (var f=new PreviewHeadFixture(true,true)) {
            f.prepare(FOLLOWUP);
            f.commit(FOLLOWUP);
            f.stream.delta(PREFIX);
            f.step();
            f.stream.finish(LENGTH);
            assertFalse(f.segments().contains(FIRST));
            assertThrows(IllegalArgumentException.class,()->f.controller.audio(1,FIRST));
            assertEquals(0,f.delivered);
        }
    }

    @Test void matchingApprovalPromotesOnlyTheFirstSegmentBehindFinalRecognition() throws Exception {
        try (var f=new PreviewHeadFixture(true,true)) {
            f.scheduler.schedule(PARTIAL,()->true,(v,e)->{});
            f.prepare(NORMAL);
            f.stream.delta("带上雨伞。");
            f.scheduler.schedule(PARTIAL,()->"partial",(v,e)->f.syntheses.add(v));
            f.scheduler.schedule(FINAL,()->"final",(v,e)->f.syntheses.add(v));
            f.commit(NORMAL);
            f.step();
            f.step();
            f.step();
            f.step();
            assertEquals(List.of("final","带上雨伞。","partial"),f.syntheses);
            assertEquals(0,f.delivered);
            f.requestAudio();
            assertEquals("hit",f.event("tts.pcm").get("draft_audio"));
        }
    }
}
