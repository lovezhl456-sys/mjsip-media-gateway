package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.rfc2833.DtmfInput;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.spi.memory.Frame;

class MediaCoreDtmfInputRegressionTest {

    private static final long SSRC = 0x12345678L;

    @Test
    void foldsRetransmissionsReorderingAndLargeDurationGapsByRtpEventIdentity() {
        DtmfInput input = input();

        input.write(packet(100, 10_000, SSRC, 1, false, 160));
        assertThat(drain(input)).isEqualTo(10);
        input.write(packet(99, 10_000, SSRC, 1, false, 320));
        input.write(packet(120, 10_000, SSRC, 1, false, 4_000));
        input.write(packet(121, 10_000, SSRC, 1, true, 4_000));

        assertThat(drain(input)).isZero();
    }

    @Test
    void keepsRapidSameDigitWithNewTimestampAcrossSequenceWrapAndMissingEndBit() {
        DtmfInput input = input();

        input.write(packet(65_535, 10_000, SSRC, 1, false, 160));
        assertThat(drain(input)).isEqualTo(10);
        // 第一事件没有 E-bit；新 timestamp 仍必须表示第二次独立按键。
        input.write(packet(0, 11_600, SSRC, 1, false, 160));

        assertThat(drain(input)).isEqualTo(10);
    }

    @Test
    void treatsSameTimestampAndDigitFromAnotherSsrcAsAnotherEvent() {
        DtmfInput input = input();

        input.write(packet(1, 10_000, SSRC, 5, false, 160));
        input.write(packet(1, 10_000, SSRC + 1, 5, false, 160));

        assertThat(drain(input)).isEqualTo(20);
    }

    private static DtmfInput input() {
        WallClock clock = new WallClock();
        return new DtmfInput(new PriorityQueueScheduler(clock), new RtpClock(clock));
    }

    private static RtpPacket packet(
            int sequence, long timestamp, long ssrc, int tone, boolean end, int duration) {
        byte[] payload = new byte[] {
            (byte) tone,
            (byte) ((end ? 0x80 : 0) | 10),
            (byte) (duration >>> 8),
            (byte) duration
        };
        RtpPacket packet = new RtpPacket(16, false);
        packet.wrap(false, 101, sequence, timestamp, ssrc, payload, 0, payload.length);
        return packet;
    }

    private static int drain(DtmfInput input) {
        int count = 0;
        Frame frame;
        while ((frame = input.evolve(0)) != null) {
            count++;
            frame.recycle();
        }
        return count;
    }
}
