package com.remond.speechgateway.media;

import com.remond.voice.trace.VoiceTrace;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class UplinkDenoiserTest {
    private static PcmPacket frame(int bytes) {
        byte[] input = new byte[bytes];
        new Random(4523).nextBytes(input);
        return new PcmPacket(input, 8000, 1234L, 9);
    }

    @Test
    void disabledAndPreAnswerForwardTheOriginal() {
        var packet = frame(320);
        assertThat(new UplinkDenoiser(false).apply(packet, true, null)).isSameAs(packet);
        assertThat(new UplinkDenoiser(true).apply(packet, false, null)).isSameAs(packet);
    }

    @Test
    void invalidFrameFallsBackForTheCall() {
        var filter = new UplinkDenoiser(true);
        var shortFrame = frame(160);
        var normal = frame(320);
        assertThat(filter.apply(shortFrame, true, null)).isSameAs(shortFrame);
        assertThat(filter.apply(normal, true, null)).isSameAs(normal);
        filter.close(VoiceTrace.NOOP);
        filter.close(VoiceTrace.NOOP);
    }

    @Test
    @Tag("uplink-denoise-native")
    void shortGapsMatchSilentFramesAndLongGapsDiscardThePreviousTail() {
        var missing = new UplinkDenoiser(true);
        var continuous = new UplinkDenoiser(true);
        var fresh = new UplinkDenoiser(true);
        try {
            byte[] voice = frame(320).pcm16le();
            for (int i = 0; i < 12; i++) {
                var packet = new PcmPacket(voice, 8000, i * 20_000_000L, i);
                missing.apply(packet, true, null);
                continuous.apply(packet, true, null);
            }
            for (int i = 12; i < 14; i++) {
                continuous.apply(new PcmPacket(new byte[320], 8000, i * 20_000_000L, i), true, null);
            }
            var next = new PcmPacket(voice, 8000, 280_000_000L, 14);
            assertThat(missing.apply(next, true, null).pcm16le())
                    .isEqualTo(continuous.apply(next, true, null).pcm16le());
            var stalled = new PcmPacket(new byte[320], 8000, 1_280_000_000L, 15);
            assertThat(missing.apply(stalled, true, null).pcm16le())
                    .isEqualTo(fresh.apply(stalled, true, null).pcm16le());
            var silence = new PcmPacket(new byte[320], 8000, 1_300_000_000L, 65);
            assertThat(missing.apply(silence, true, null).pcm16le())
                    .isEqualTo(fresh.apply(silence, true, null).pcm16le());
        } finally {
            missing.close(VoiceTrace.NOOP);
            continuous.close(VoiceTrace.NOOP);
            fresh.close(VoiceTrace.NOOP);
        }
    }

    @Test
    @Tag("uplink-denoise-native")
    void nativeFilterPreservesFrameIdentityAndResetsOnlyOnAnInputCut() {
        var filter = new UplinkDenoiser(true);
        var other = new UplinkDenoiser(true);
        try {
            var input = frame(320);
            var first = filter.apply(input, true, null);
            assertThat(first).isNotSameAs(input);
            assertThat(first.sampleRate()).isEqualTo(input.sampleRate());
            assertThat(first.timestampNs()).isEqualTo(input.timestampNs());
            assertThat(first.mediaCycle()).isEqualTo(input.mediaCycle());
            assertThat(first.pcm16le()).hasSize(320).isNotEqualTo(input.pcm16le());
            assertThat(filter.apply(input, true, null).pcm16le()).isNotEqualTo(first.pcm16le());
            assertThat(other.apply(input, true, null).pcm16le()).isEqualTo(first.pcm16le());
            assertThat(filter.apply(input, true, 1000L).pcm16le()).isEqualTo(first.pcm16le());
        } finally {
            filter.close(VoiceTrace.NOOP);
            other.close(VoiceTrace.NOOP);
        }
    }
}
