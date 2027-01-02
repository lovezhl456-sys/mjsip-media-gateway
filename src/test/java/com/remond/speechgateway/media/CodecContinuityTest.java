package com.remond.speechgateway.media;

import com.remond.speechgateway.media.engine.G711;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.rtp.RtpClock;
import org.restcomm.media.core.rtp.jitter.FixedJitterBuffer;
import org.restcomm.media.core.scheduler.WallClock;
import org.restcomm.media.core.sdp.format.AVProfile;

class CodecContinuityTest {
    @Test void allPcmValuesRoundTripMonotonicallyEvenAtSaturation() {
        for (int pt : new int[]{0, 8}) {
            int last = Short.MIN_VALUE;
            for (int start = Short.MIN_VALUE; start <= Short.MAX_VALUE; start += 160) {
                byte[] input = new byte[320];
                for (int i = 0; i < 160; i++) {
                    int s = Math.min(start + i, Short.MAX_VALUE);
                    input[2*i]=(byte) s;
                    input[2*i+1]=(byte) (s >> 8);
                }
                byte[] pcm=G711.decode(G711.encode(input,pt),pt);
                for (int i=0; i<160; i++) {
                    int s=Math.min(start+i,Short.MAX_VALUE);
                    int y=(short)((pcm[2*i]&255) | pcm[2*i+1]<<8);
                    if (y<last || Math.abs(s-y)>650) fail("PT"+pt+" PCM "+s+" -> "+y+" previous "+last);
                    last=y;
                }
            }
        }
    }

    @Test void drainingTheQueueCannotResurrectLateAudio() {
        var q=new FixedJitterBuffer(new RtpClock(new WallClock()),20);
        q.setListener(()->{});
        for (int i:new int[]{9,11,10,10,10,10,10,10,12,13}) {
            var packet=new RtpPacket(false);
            packet.wrap(false,0,i,i*160L,888,new byte[160],0,160);
            q.write(packet,AVProfile.audio.find(0));
            var frame=q.read(0);
            if (i==10) assertNull(frame);
            else {
                assertNotNull(frame);
                assertEquals(i,frame.getSequenceNumber());
                frame.recycle();
            }
        }
        assertEquals(6,q.getDropped());
    }
}
