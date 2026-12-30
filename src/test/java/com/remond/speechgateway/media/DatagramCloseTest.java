package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.network.deprecated.channel.MultiplexedChannel;
import org.restcomm.media.core.network.deprecated.channel.PacketHandler;

@SuppressWarnings("deprecation")
class DatagramCloseTest {
    private static final InetSocketAddress LOCAL = new InetSocketAddress("127.0.0.1", 0);
    private final PacketHandler protocol = mock(PacketHandler.class);

    private static final class Receiver extends MultiplexedChannel {
        Receiver(PacketHandler protocol) {
            handlers.addHandler(protocol);
        }
    }

    @Test
    void hangupBetweenPacketReadAndAddressLookupDoesNotDispatchTheLastDatagram() throws Exception {
        var receiver = new Receiver(protocol);
        try (var sender = DatagramChannel.open(); var socket = DatagramChannel.open()) {
            sender.bind(LOCAL);
            socket.bind(LOCAL);
            socket.connect(sender.getLocalAddress());
            receiver.open(socket);
            when(protocol.canHandle(any(byte[].class))).thenAnswer(call -> {
                receiver.close();
                return true;
            });
            sender.send(ByteBuffer.wrap(new byte[]{11, 22}), socket.getLocalAddress());
            receiver.receive();
            assertThat(socket.isOpen()).isFalse();
            assertThat(receiver.hasPendingData()).isFalse();
            verify(protocol, never()).handle(any(), anyInt(), anyInt(), any(), any());
        }
    }

    @Test
    void inFlightDatagramCannotBeDeliveredUnderReplacementAddresses() throws Exception {
        var receiver = new Receiver(protocol);
        try (var sender = DatagramChannel.open(); var first = DatagramChannel.open(); var second = DatagramChannel.open()) {
            sender.bind(LOCAL);
            for (var transport : new DatagramChannel[]{first, second}) {
                transport.bind(LOCAL);
                transport.connect(sender.getLocalAddress());
            }
            receiver.open(first);
            var swap = new AtomicBoolean(true);
            when(protocol.canHandle(any(byte[].class))).thenAnswer(call -> {
                if (swap.getAndSet(false)) {
                    receiver.close();
                    receiver.open(second);
                }
                return true;
            });
            when(protocol.handle(any(), anyInt(), anyInt(), any(), any())).thenReturn(new byte[]{44});
            sender.send(ByteBuffer.wrap(new byte[]{11}), first.getLocalAddress());
            receiver.receive();
            assertThat(receiver.hasPendingData()).isFalse();
            sender.send(ByteBuffer.wrap(new byte[]{22}), second.getLocalAddress());
            receiver.receive();
            verify(protocol).handle(new byte[]{22}, 1, 0, (InetSocketAddress) second.getLocalAddress(),
                    (InetSocketAddress) sender.getLocalAddress());
            assertThat(receiver.hasPendingData()).isTrue();
        }
    }

    @Test
    void closeDuringRemoteLookupIsBenignButOtherErrorsPropagate() throws Exception {
        var receiver = new Receiver(protocol);
        var transport = mock(DatagramChannel.class);
        var open = new AtomicBoolean(true);
        when(transport.isOpen()).thenAnswer(call -> open.get());
        when(transport.isConnected()).thenReturn(true);
        when(transport.receive(any())).thenAnswer(call -> {
            call.getArgument(0, ByteBuffer.class).put((byte) 3);
            return LOCAL;
        });
        when(protocol.canHandle(any(byte[].class))).thenReturn(true);
        when(transport.getLocalAddress()).thenReturn(LOCAL);
        when(transport.getRemoteAddress()).thenThrow(new IOException("lookup failure"))
                .thenAnswer(call -> {
                    open.set(false);
                    throw new ClosedChannelException();
                });
        receiver.open(transport);
        assertThatThrownBy(receiver::receive).isInstanceOf(IOException.class).hasMessage("lookup failure");
        receiver.receive();
        verify(protocol, never()).handle(any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void closeDuringHandlingDoesNotQueueAReplyForAnotherCall() throws Exception {
        var receiver = new Receiver(protocol);
        try (var sender = DatagramChannel.open(); var socket = DatagramChannel.open()) {
            sender.bind(LOCAL);
            socket.bind(LOCAL);
            socket.connect(sender.getLocalAddress());
            receiver.open(socket);
            when(protocol.canHandle(any(byte[].class))).thenReturn(true);
            when(protocol.handle(any(), anyInt(), anyInt(), any(), any())).thenAnswer(call -> {
                receiver.close();
                return new byte[]{55};
            });
            sender.send(ByteBuffer.wrap(new byte[]{33}), socket.getLocalAddress());
            receiver.receive();
            assertThat(receiver.hasPendingData()).isFalse();
        }
    }

    @Test
    void replyQueuedBeforeRebindCannotReachTheReplacementPeer() throws Exception {
        var receiver = new Receiver(protocol);
        try (var sender = DatagramChannel.open(); var first = DatagramChannel.open(); var second = DatagramChannel.open()) {
            sender.bind(LOCAL);
            first.bind(LOCAL);
            first.connect(sender.getLocalAddress());
            second.bind(LOCAL);
            second.connect(sender.getLocalAddress());
            receiver.open(first);
            when(protocol.canHandle(any(byte[].class))).thenReturn(true);
            when(protocol.handle(any(), anyInt(), anyInt(), any(), any())).thenReturn(new byte[]{77});
            sender.send(ByteBuffer.wrap(new byte[]{11}), first.getLocalAddress());
            receiver.receive();
            assertThat(receiver.hasPendingData()).isTrue();
            receiver.close();
            receiver.open(second);
            receiver.send();
            sender.configureBlocking(false);
            assertThat(sender.receive(ByteBuffer.allocate(8))).isNull();
            assertThat(receiver.hasPendingData()).isFalse();
            sender.send(ByteBuffer.wrap(new byte[]{22}), second.getLocalAddress());
            receiver.receive();
            receiver.send();
            sender.configureBlocking(true);
            var reply = new java.net.DatagramPacket(new byte[16], 16);
            sender.socket().setSoTimeout(800);
            sender.socket().receive(reply);
            assertThat(reply.getAddress()).isEqualTo(LOCAL.getAddress());
            assertThat(reply.getPort()).isEqualTo(second.socket().getLocalPort());
            assertThat(reply.getData()[0]).isEqualTo((byte) 77);
        }
    }
}
