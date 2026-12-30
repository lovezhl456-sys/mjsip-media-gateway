package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtcp.RtcpBye;
import org.restcomm.media.core.rtcp.RtcpHandler;
import org.restcomm.media.core.rtcp.RtcpPacket;
import org.restcomm.media.core.rtcp.RtcpPacketFactory;
import org.restcomm.media.core.rtcp.RtcpReceiverReport;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.statistics.RtpMember;
import org.restcomm.media.core.rtp.statistics.RtpStatistics;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.scheduler.Scheduler;

class RtcpMemberConcurrencyTest {
    private static final long REMOTE = 1234L;

    @Test
    void concurrentFirstRtpAndRtcpReceptionRegisterOneMember() throws Exception {
        var missing = new CyclicBarrier(2);
        var statistics = new RtpStatistics(clock()) {
            @Override
            public RtpMember getMember(long ssrc) {
                RtpMember member = super.getMember(ssrc);
                if (ssrc == REMOTE && member == null) {
                    try {
                        missing.await(2, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return member;
            }
        };
        var ready = Executors.newFixedThreadPool(2);
        try {
            var rtp = ready.submit(() -> statistics.onRtpReceive(rtp()));
            var rtcp = ready.submit(() -> statistics.onRtcpReceive(report(null)));
            rtp.get(3, TimeUnit.SECONDS);
            rtcp.get(3, TimeUnit.SECONDS);
            assertThat(statistics.getMembersList()).contains(REMOTE).hasSize(2);
            assertThat(statistics.getMembers()).isEqualTo(2);
            assertThat(statistics.getRtpPacketsReceived()).isEqualTo(1);
        } finally {
            ready.shutdownNow();
        }
    }

    @Test
    void senderAndReceiverReportsSurviveRemovalAfterTheSnapshot() {
        for (boolean sender : List.of(false, true)) {
            var bye = new RtcpBye(false);
            bye.addSsrc(REMOTE);
            var statistics = new RtpStatistics(clock()) {
                @Override
                public List<RtpMember> snapshotMembers() {
                    List<RtpMember> members = super.snapshotMembers();
                    onRtcpReceive(report(bye));
                    return members;
                }
            };
            statistics.onRtpReceive(rtp());
            if (sender) {
                statistics.onRtpSent(rtp());
            }
            assertThat(RtcpPacketFactory.buildReport(statistics).getReport().getReportBlock(REMOTE)).isNotNull();
            assertThat(statistics.isMember(REMOTE)).isFalse();
            assertThat(RtcpPacketFactory.buildReport(statistics).getReport().getReportBlocks()).isEmpty();
        }
    }

    @Test
    void reportRearmsAfterMemberLeavesAndCannotRearmAfterLocalClose() {
        var tasks = new ArrayDeque<Runnable>();
        Scheduler scheduler = mock(Scheduler.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    tasks.addLast(invocation.getArgument(0));
                    return mock(ScheduledFuture.class);
                });
        var now = new AtomicLong();
        var bye = new RtcpBye(false);
        bye.addSsrc(REMOTE);
        var statistics = new RtpStatistics(clock()) {
            @Override
            public long getCurrentTime() {
                return now.get();
            }

            @Override
            public long rtcpInterval(boolean initial) {
                return 100;
            }

            @Override
            public List<RtpMember> snapshotMembers() {
                List<RtpMember> members = super.snapshotMembers();
                onRtcpReceive(report(bye));
                return members;
            }
        };
        var handler = new RtcpHandler(scheduler, statistics);
        handler.joinRtpSession();
        statistics.onRtpReceive(rtp());
        now.set(100);
        tasks.removeFirst().run();
        assertThat(statistics.isMember(REMOTE)).isFalse();
        assertThat(tasks).hasSize(1);

        handler.leaveRtpSession();
        now.set(200);
        tasks.removeFirst().run();
        assertThat(tasks).isEmpty();
    }

    private static RtpClock clock() {
        var clock = new RtpClock(new WallClock());
        clock.setClockRate(8000);
        return clock;
    }

    private static RtpPacket rtp() {
        var packet = new RtpPacket(172, false);
        byte[] payload = new byte[160];
        packet.wrap(false, 0, 1, 160, REMOTE, payload, 0, payload.length);
        return packet;
    }

    private static RtcpPacket report(RtcpBye bye) {
        return new RtcpPacket(new RtcpReceiverReport(false, REMOTE), null, bye);
    }
}
