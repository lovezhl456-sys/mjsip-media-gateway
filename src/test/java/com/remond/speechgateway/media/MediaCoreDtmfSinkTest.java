package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;

class MediaCoreDtmfSinkTest {

    @Test
    void emitsEachSyntheticEventOnceIncludingRapidRepeatedDigit() throws Exception {
        MediaCoreDtmfSink sink = new MediaCoreDtmfSink(
                "dtmf-test", 1, new PriorityQueueScheduler(new WallClock()));
        List<DtmfPacket> received = new ArrayList<>();
        sink.setListener(received::add);

        transferSyntheticEvent(sink, 1);
        transferSyntheticEvent(sink, 1);

        assertThat(received).containsExactly(new DtmfPacket("1", 0), new DtmfPacket("1", 0));
    }

    private static void transferSyntheticEvent(MediaCoreDtmfSink sink, int tone) throws Exception {
        for (int index = 0; index < 10; index++) {
            int duration = index * 160;
            Frame frame = Memory.allocate(4);
            byte[] data = frame.getData();
            data[0] = (byte) tone;
            data[1] = (byte) (index < 7 ? 10 : 0x8a);
            data[2] = (byte) (duration >>> 8);
            data[3] = (byte) duration;
            frame.setOffset(0);
            frame.setLength(4);
            sink.onMediaTransfer(frame);
        }
    }
}
