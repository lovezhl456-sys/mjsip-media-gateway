package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtcp.RtcpHandler;
import org.restcomm.media.core.rtcp.RtcpPacket;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.statistics.RtpStatistics;
import org.restcomm.media.core.scheduler.Scheduler;
import org.restcomm.media.core.scheduler.WallClock;

class RtcpDeliveryTest {
    private long now;
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

    private RtcpHandler start(DatagramChannel channel) {
        var scheduler = mock(Scheduler.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(call -> {
                    tasks.add(call.getArgument(0));
                    return mock(ScheduledFuture.class);
                });
        var clock = new RtpClock(new WallClock());
        clock.setClockRate(8000);
        var stats = new RtpStatistics(clock, 8765L, "loopback") {
            @Override
            public long getCurrentTime() { return now; }
            @Override
            public long rtcpInterval(boolean initial) { return 100; }
        };
        var handler = new RtcpHandler(scheduler, stats);
        handler.setChannel(channel);
        handler.joinRtpSession();
        return handler;
    }

    private void tick() {
        now += 100;
        tasks.removeFirst().run();
    }

    private RtcpPacket receive(DatagramSocket socket) throws Exception {
        var datagram = new DatagramPacket(new byte[2048], 2048);
        socket.receive(datagram);
        var packet = new RtcpPacket();
        packet.decode(Arrays.copyOf(datagram.getData(), datagram.getLength()), 0);
        return packet;
    }

    @Test
    void observesTwoPeriodicReportsOneByeAndNoLateReportOnLoopback() throws Exception {
        try (var listener = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
                var sender = DatagramChannel.open()) {
            sender.connect(listener.getLocalSocketAddress());
            listener.setSoTimeout(650);
            var handler = start(sender);
            for (int i = 0; i < 2; i++) {
                tick();
                var packet = receive(listener);
                assertThat(packet.getReport()).isNotNull();
                assertThat(packet.hasBye()).isFalse();
                assertThat(handler.isInitial()).isFalse();
            }
            handler.leaveRtpSession();
            assertThat(receive(listener).hasBye()).isTrue();
            tick();
            handler.leaveRtpSession();
            assertThat(tasks).isEmpty();
            listener.setSoTimeout(100);
            assertThatThrownBy(() -> receive(listener)).isInstanceOf(SocketTimeoutException.class);
        }
    }

    @Test
    void transientPortErrorDoesNotStopReportsOrConfuseByeWithLiveReport() throws Exception {
        var channel = mock(DatagramChannel.class);
        var peer = new InetSocketAddress("127.0.0.1", 46001);
        when(channel.isOpen()).thenReturn(true);
        when(channel.isConnected()).thenReturn(true);
        when(channel.getRemoteAddress()).thenReturn(peer);
        when(channel.send(any(ByteBuffer.class), eq(peer)))
                .thenThrow(new PortUnreachableException("fixture report"))
                .thenAnswer(call -> ((ByteBuffer) call.getArgument(0)).remaining())
                .thenThrow(new PortUnreachableException("fixture bye"));
        var handler = start(channel);
        tick();
        assertThat(handler.isJoined()).isTrue();
        assertThat(handler.isInitial()).isTrue();
        assertThat(tasks).hasSize(1);
        tick();
        assertThat(handler.isInitial()).isFalse();
        handler.leaveRtpSession();
        tick();
        assertThat(handler.isJoined()).isFalse();
        assertThat(tasks).isEmpty();
        verify(channel, times(3)).send(any(ByteBuffer.class), eq(peer));
    }
}
