package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.jitter.FixedJitterBuffer;
import org.restcomm.media.core.rtp.statistics.RtpMember;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.format.AVProfile;
import org.restcomm.media.core.spi.memory.Frame;

class MediaCoreRtpRolloverTest {
    private static final int SAMPLES_PER_FRAME = 160;
    private static final long NEAR_TIMESTAMP_WRAP = (1L << 32) - 5 * SAMPLES_PER_FRAME;

    @Test
    void mediaTimestampsRemainContinuousWhenAdjacentPacketsCrossTheWrapOutOfOrder() {
        var jitter = new FixedJitterBuffer(new RtpClock(new WallClock()), 50);
        var format = AVProfile.audio.find(0);
        List<PlayedFrame> played = new ArrayList<>();
        int[] packetOrder = {0, 1, 2, 3, 5, 4, 6, 7, 8, 9, 10, 11};
        for (int index = 0; index < packetOrder.length; index++) {
            int packet = packetOrder[index];
            jitter.write(rtp(10 + packet, NEAR_TIMESTAMP_WRAP + SAMPLES_PER_FRAME * packet), format);
            if (index >= 3) {
                read(jitter, played);
            }
        }
        while (read(jitter, played)) {
            // Drain the remaining playout window.
        }

        assertThat(played).extracting(PlayedFrame::sequence)
                .containsExactlyElementsOf(LongStream.range(10, 22).boxed().toList());
        for (int index = 1; index < played.size(); index++) {
            assertThat(played.get(index).timestamp() - played.get(index - 1).timestamp()).isEqualTo(20_000_000L);
        }
        assertThat(jitter.getDropped()).isZero();
    }

    @Test
    void rtcpSequenceCountsOneWrapEvenWhenAPreviousPacketArrivesLate() {
        var member = new RtpMember(new RtpClock(new WallClock()), 1234);
        int[] order = {65_532, 65_533, 65_534, 65_535, 0, 2, 1, 3};
        for (int index = 0; index < order.length; index++) {
            member.onReceiveRtp(rtp(order[index], SAMPLES_PER_FRAME * index));
        }

        assertThat(member.getExtHighSequence()).isEqualTo(65_539);
        assertThat(member.getSequenceCycle()).isEqualTo(1);
    }

    @Test
    void rtcpJitterDoesNotSpikeWhenTimelyPacketsWrapTheirTimestamps() {
        AtomicLong arrival = new AtomicLong(8_000);
        var clock = new RtpClock(new WallClock()) {
            @Override
            public long getLocalRtpTime() {
                return arrival.get();
            }
        };
        var member = new RtpMember(clock, 1234);
        for (int index = 0; index < 12; index++) {
            member.onReceiveRtp(rtp(10 + index, NEAR_TIMESTAMP_WRAP + SAMPLES_PER_FRAME * index));
            arrival.addAndGet(SAMPLES_PER_FRAME);
        }

        assertThat(member.getJitter()).isZero();
    }

    private static RtpPacket rtp(int sequence, long timestamp) {
        var packet = new RtpPacket(false);
        var payload = new byte[SAMPLES_PER_FRAME];
        packet.wrap(false, 0, sequence, timestamp & 0xffff_ffffL, 1234, payload, 0, payload.length);
        return packet;
    }

    private static boolean read(FixedJitterBuffer jitter, List<PlayedFrame> played) {
        Frame frame = jitter.read(0);
        if (frame == null) {
            return false;
        }
        played.add(new PlayedFrame(frame.getSequenceNumber(), frame.getTimestamp()));
        frame.recycle();
        return true;
    }

    private record PlayedFrame(long sequence, long timestamp) {}
}
