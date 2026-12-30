package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.SpeechBackend;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FailureNoticeTest {
    private final ArrayDeque<Runnable> receipts=new ArrayDeque<>();
    private final ArrayDeque<Runnable> callbacks=new ArrayDeque<>();
    private final List<String> trace=new ArrayList<>();
    private final List<byte[]> audio=new ArrayList<>();
    private long generation=7;
    private int ended;
    private boolean rejected;
    private final SpeechBackend.Output output=new SpeechBackend.Output() {
        @Override public boolean offerModelAudio(long current,byte[] pcm,int rate,Runnable receipt) {
            assertEquals(7,current);
            assertEquals(24000,rate);
            assertEquals(960,pcm.length);
            if (rejected) return false;
            audio.add(pcm);
            receipts.add(receipt);
            return true;
        }
        @Override public void play(long current,byte[] pcm,int rate) { fail("必须按帧等回执"); }
        @Override public void transcript(long current,String text) { fail("本地提示不能写入会话转写"); }
        @Override public long interrupt(String reason) { return fail("不应抢回新代次"); }
    };
    private final FailureNotice notice=new FailureNotice(6,7,10L,()->generation,output,
            callbacks::add,trace::add,()->ended++);

    private byte[] pcm() {
        var pcm=new byte[960*4+2];
        for (int i=0;i<=4;i++) pcm[i*960]=(byte)(i+1);
        return pcm;
    }

    private void send() {
        receipts.remove().run();
        callbacks.remove().run();
    }

    @Test void oneNoticeIsOrderedAndOnlyLastActualReceiptFinishesTheCall() {
        notice.accept(pcm());
        notice.accept(pcm());
        assertEquals(3,receipts.size());
        assertEquals(0,ended);
        for (int i=0;i<4;i++) {
            send();
            assertTrue(receipts.size()<=3);
            assertEquals(0,ended);
        }
        assertEquals(List.of("notice_first_sent"),trace);
        send();
        assertEquals(1,ended);
        assertEquals(List.of("notice_first_sent","notice_done"),trace);
        assertEquals(List.of(1,2,3,4,5),audio.stream().map(a->(int)a[0]).toList());
        assertEquals(0,audio.get(4)[959]);
        notice.watch(Long.MAX_VALUE);
        notice.interrupt();
        assertEquals(1,ended);
    }

    @Test void changedGenerationBetweenNetworkReceiptAndDispatchNeverRefillsOldSound() {
        notice.accept(pcm());
        receipts.remove().run();
        generation++;
        callbacks.remove().run();
        while (!receipts.isEmpty()) send();
        assertEquals(3,audio.size());
        assertEquals(List.of("notice_interrupted"),trace);
        assertEquals(1,ended);
    }

    @Test void handoffDuringSynthesisSuppressesEvenTheFirstFrame() {
        generation++;
        notice.accept(pcm());
        assertTrue(audio.isEmpty());
        assertEquals(List.of("notice_interrupted"),trace);
        assertEquals(1,ended);
    }

    @Test void stalledSynthesisCannotReopenAfterTimeout() {
        notice.watch(8_000_000_009L);
        assertEquals(0,ended);
        notice.watch(8_000_000_010L);
        notice.accept(pcm());
        assertEquals(List.of("notice_timeout"),trace);
        assertTrue(audio.isEmpty());
        assertEquals(1,ended);
    }

    @Test void missingRtpReceiptsHaveTheSameDeadlineAndCannotResumeAfterIt() {
        notice.accept(pcm());
        send();
        notice.watch(9_000_000_000L);
        while (!receipts.isEmpty()) send();
        assertEquals(List.of("notice_first_sent","notice_timeout"),trace);
        assertEquals(4,audio.size());
        assertEquals(1,ended);
    }

    @Test void rejectionDoesNotResendFrames() {
        rejected=true;
        notice.accept(pcm());
        rejected=false;
        notice.accept(pcm());
        assertEquals(1,ended);
        assertTrue(audio.isEmpty());
        assertEquals(List.of("notice_failed"),trace);
    }

    @Test void silentMalformedAndMissingNoticeAudioNeverEnterPlayback() {
        for (var pcm:new byte[][]{null,new byte[0],new byte[960],new byte[]{1},new byte[48000*6+2]}) {
            var player=new FailureNotice(9,7,10L,()->generation,output,callbacks::add,trace::add,()->ended++);
            player.accept(pcm);
            player.accept(pcm());
        }
        assertEquals(5,ended);
        assertTrue(trace.stream().allMatch("notice_failed"::equals));
        assertTrue(audio.isEmpty());
    }
}
