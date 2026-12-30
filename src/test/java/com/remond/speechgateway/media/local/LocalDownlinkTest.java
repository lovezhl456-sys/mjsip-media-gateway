package com.remond.speechgateway.media.local;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restcomm.media.core.rtp.RtpPacket;

class LocalDownlinkTest {
    private final String id="probe-"+"a".repeat(32);

    @Test void rejectOtherPeersAndUnknownFiles(@TempDir Path root) throws Exception {
        assertNull(LocalDownlink.endpoint(root,"../"+id,47600,47700));
        assertNull(LocalDownlink.endpoint(root,id,47601,47700));
        assertNull(LocalDownlink.endpoint(root,id,47600,47702));
        assertNull(LocalDownlink.endpoint(root,id,47680,47700));
        assertNull(LocalDownlink.endpoint(root,id,47600,48212));
        Path file=LocalDownlink.endpoint(root,id,47678,48208);
        assertEquals(root,file.getParent());
        Files.writeString(file,"retain");
        assertNull(LocalDownlink.bind(file));
        assertEquals("retain",Files.readString(file));
    }

    private static RtpPacket audio(int seq) {
        var packet = new RtpPacket(false);
        var buffer = ByteBuffer.allocate(172);
        buffer.putShort((short)0x8000).putShort((short)seq).putInt(seq*160).putInt(44);
        while (buffer.hasRemaining()) buffer.put((byte)seq);
        packet.wrap(buffer.array());
        return packet;
    }

    private static void check(LocalDownlink.Receiver receiver, int seq) {
        var target=ByteBuffer.allocate(172);
        assertEquals(172,receiver.read(target));
        assertArrayEquals(audio(seq).getRawData(),target.array());
    }

    @Test void mirrorNeverMovesOriginalPacketAndCanHandOff() throws Exception {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"));
        Path root=Files.createTempDirectory(Path.of("."),"wire-");
        Path file=root.resolve("media");
        try {
            try (var selector=Selector.open(); var sender=LocalDownlink.bind(file)) {
                assertNotNull(sender);
                try (var first=LocalDownlink.connect(file,selector)) {
                    assertNotNull(first);
                    var packet=audio(65535);
                    packet.getBuffer().position(79);
                    sender.sent(packet);
                    assertEquals(79,packet.getBuffer().position());
                    check(first,65535);
                    var invalid=audio(12);
                    invalid.getBuffer().put(1,(byte)101);
                    sender.sent(invalid);
                    assertEquals(0,first.read(ByteBuffer.allocate(172)));
                    try (var second=LocalDownlink.connect(file,selector)) {
                        assertNotNull(second);
                        sender.sent(audio(0));
                        check(second,0);
                        assertEquals(0,first.read(ByteBuffer.allocate(172)));
                    }
                    sender.sent(audio(1));
                }
            }
            assertFalse(Files.exists(file));
        } finally {
            Files.deleteIfExists(file);
            Files.delete(root);
        }
    }

    @Test void separateReceiversReconnectWithoutStealingEachOthersPackets() throws Exception {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"));
        Path dir = Files.createTempDirectory(Path.of("."),"hot-");
        Path a=dir.resolve("a"), b=LocalDownlink.secondary(a);
        try {
            try (var sender=LocalDownlink.publish(a,true);
                 var first=LocalDownlink.connect(a,null); var second=LocalDownlink.connect(b,null)) {
                assertNotNull(first);
                assertNotNull(second);
                sender.sent(audio(65535));
                check(first,65535);
                check(second,65535);
                try (var renewed=LocalDownlink.connect(a,null)) {
                    sender.sent(audio(0));
                    check(renewed,0);
                    check(second,0);
                    assertEquals(0,first.read(ByteBuffer.allocate(172)));
                }
                sender.sent(audio(1));
                check(second,1);
            }
            assertFalse(Files.exists(a));
            assertFalse(Files.exists(b));
        } finally {
            Files.deleteIfExists(a);
            Files.deleteIfExists(b);
            Files.delete(dir);
        }
    }

    @Test void shortReadWaitsForRemainderAndDropsPartialTailAtEof() throws Exception {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"));
        Path root=Files.createTempDirectory(Path.of("."),"wire-");
        Path file=root.resolve("s");
        try (var server=ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            var address=UnixDomainSocketAddress.of(file);
            server.bind(address);
            try (var writer=SocketChannel.open(address); var channel=server.accept();
                 var selector=Selector.open(); var reader=new LocalDownlink.Receiver(channel)) {
                channel.configureBlocking(false);
                byte[] bytes=audio(7).getRawData();
                assertEquals(30,writer.write(ByteBuffer.wrap(bytes,0,30)));
                var target=ByteBuffer.allocate(172);
                assertEquals(0,reader.read(target));
                assertEquals(0,target.position());
                assertTrue(reader.attach(selector));
                assertNotNull(channel.keyFor(selector));
                writer.write(ByteBuffer.wrap(bytes,30,142));
                check(reader,7);
                writer.write(ByteBuffer.wrap(bytes,0,14));
                writer.shutdownOutput();
                assertEquals(0,reader.read(target));
                assertEquals(0,reader.read(target));
                assertEquals(0,target.position());
                assertFalse(channel.isOpen());
            }
        } finally {
            Files.deleteIfExists(file);
            Files.delete(root);
        }
    }
}
