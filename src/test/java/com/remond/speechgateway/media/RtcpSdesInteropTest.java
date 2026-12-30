package com.remond.speechgateway.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtcp.RtcpBye;
import org.restcomm.media.core.rtcp.RtcpPacket;
import org.restcomm.media.core.rtcp.RtcpReceiverReport;
import org.restcomm.media.core.rtcp.RtcpSdes;
import org.restcomm.media.core.rtcp.RtcpSdesChunk;
import org.restcomm.media.core.rtcp.RtcpSdesItem;

class RtcpSdesInteropTest {
    @Test
    void preservesBothSourcesAndTheFollowingByeInACompoundPacket() {
        long firstSource = 0x10203040L;
        long secondSource = 0x00203040L;
        var report = new RtcpReceiverReport(false, firstSource);
        var sdes = new RtcpSdes(false);
        sdes.addRtcpSdesChunk(source(firstSource, "phone-a"));
        sdes.addRtcpSdesChunk(source(secondSource, "phone-b"));
        var bye = new RtcpBye(false);
        bye.addSsrc(firstSource);

        var outgoing = new RtcpPacket(report, sdes, bye);
        byte[] buffer = new byte[256];
        int length = outgoing.encode(buffer, 0);
        var incoming = new RtcpPacket();

        assertEquals(length, incoming.decode(Arrays.copyOf(buffer, length), 0));
        RtcpSdesChunk[] sources = incoming.getSdes().getSdesChunks();
        assertEquals(2, sources.length);
        assertEquals(firstSource, sources[0].getSsrc());
        assertEquals("phone-a", sources[0].getCname());
        assertEquals(secondSource, sources[1].getSsrc());
        assertEquals("phone-b", sources[1].getCname());
        assertTrue(incoming.hasBye());
        assertEquals(firstSource, incoming.getBye().getSsrcs()[0]);
    }

    private static RtcpSdesChunk source(long ssrc, String cname) {
        var source = new RtcpSdesChunk(ssrc);
        source.addRtcpSdesItem(new RtcpSdesItem(RtcpSdesItem.RTCP_SDES_CNAME, cname));
        return source;
    }
}
