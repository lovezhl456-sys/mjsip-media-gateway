package com.remond.speechgateway.media.dsp;

import static org.junit.jupiter.api.Assertions.*;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.MediaCoreRuntime;
import com.remond.speechgateway.media.MediaSessionPort;
import com.remond.speechgateway.media.MediaSessionSpec;
import com.remond.speechgateway.media.engine.AudioContext;
import com.remond.speechgateway.media.engine.AudioOrigin;
import com.remond.speechgateway.service.SdpMediaOfferBuilder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.restcomm.media.core.spi.memory.Memory;

@Tag("media-engine")
class WidebandRtpTest {
    private static final String HOST="127.0.0.1";
    private static int range(int start,int count) {
        for(int base=start;base<start+3000;base+=count) {
            var sockets=new java.util.ArrayList<DatagramSocket>();
            try {
                for(int i=0;i<count;i++) sockets.add(new DatagramSocket(new InetSocketAddress(HOST,base+i)));
                return base;
            } catch (SocketException busy) {
                // 同一段的 RTP 和 RTCP 必须同时可用。
            } finally {sockets.forEach(DatagramSocket::close);}
        }
        throw new IllegalStateException("没有可用的回环端口");
    }

    @ParameterizedTest
    @EnumSource(value=Codec.class,names={"G722","G729","OPUS"})
    void realSocketsCarryCodecClockAndTheUnmixedWidebandSignal(Codec codec) throws Exception {
        String old=System.getProperty("mjsip.media.codecs");
        System.setProperty("mjsip.media.codecs","true");
        try { exercise(codec); }
        finally {
            if(old==null)System.clearProperty("mjsip.media.codecs");else System.setProperty("mjsip.media.codecs",old);
        }
    }

    private void exercise(Codec codec)throws Exception {
        int local=range(44000,4),remote=range(53000,2);
        var profile=CodecProfile.of(codec,codec==Codec.OPUS?115:codec.payloadType(),"useinbandfec=1");
        var config=new GatewayProperties(new GatewayProperties.Sip(HOST,0,HOST),
                new GatewayProperties.Media(HOST,HOST,local,local+2,20,30),new GatewayProperties.Agent(16000,2000));
        var addr=InetAddress.getByName(HOST);
        var sdp=SdpMediaOfferBuilder.buildNegotiated(new SdpMediaOfferBuilder.RemoteRtp(HOST,remote),
                profile,108,codec.clockRate());
        try(var socket=new DatagramSocket(remote,addr);var control=new DatagramSocket(remote+1,addr);
            var peer=new NativeCodec(profile)) {
            var meter=new SimpleMeterRegistry();
            var runtime=new MediaCoreRuntime(config,meter);
            runtime.start();
            try(var session=runtime.open(new MediaSessionSpec("native-"+codec,sdp,36))) {
                assertTrue(session.sdpAnswer().toLowerCase().contains(profile.mapping().toLowerCase()),session.sdpAnswer());
                int port=Integer.parseInt(session.localRtpAddress().split(":")[1]);
                var incoming=new CountDownLatch(2);
                var tone=signal(codec);
                session.setPcmListener(p->{
                    if(!p.original())return;
                    if(codec==Codec.G729) {
                        if(power(p.pcm16le())>400) incoming.countDown();
                    } else if(p.wide16()!=null && power(p.wide16())>500)incoming.countDown();
                });
                var tx=new CountDownLatch(8);
                byte[] reference=codec==Codec.G729?tone:new byte[320];
                var f=Memory.allocate(320);
                f.setOffset(0);
                f.setLength(320);
                f.setPlaybackGeneration(1);
                System.arraycopy(reference,0,f.getData(),0,320);
                if(codec!=Codec.G729)f.setAudioContext(new AudioContext(AudioOrigin.ORIGINAL,tone));
                try {
                    for(int i=0;i<22;i++) {
                        var bytes=peer.encode(f,0);
                        var data=ByteBuffer.allocate(12+bytes.length).put((byte)0x80).put((byte)profile.pt())
                                .putShort((short)(100+i)).putInt(8000+i*codec.clockRate()/50).putInt(55).put(bytes).array();
                        socket.send(new DatagramPacket(data,data.length,addr,port));
                        if(i<8)assertTrue(session.offerWide(1,reference,codec==Codec.G729?null:tone,tx::countDown,true));
                        Thread.sleep(20);
                    }
                } finally {f.recycle();}
                assertTrue(incoming.await(2,TimeUnit.SECONDS),session.audioMetrics().toString());
                assertTrue(tx.await(3,TimeUnit.SECONDS),session.audioMetrics().toString());
                socket.setSoTimeout(2000);
                long last=-1;int count=0,ssrc=0;
                for(int i=0;i<8;i++) {
                    var received=new DatagramPacket(new byte[1500],1500);
                    socket.receive(received);
                    var wire=ByteBuffer.wrap(received.getData());
                    assertEquals(profile.pt(),wire.get(1)&127);
                    ssrc=wire.getInt(8);
                    long stamp=Integer.toUnsignedLong(wire.getInt(4));
                    if(last>=0) {
                        long delta=(stamp-last)&0xffffffffL;
                        assertTrue(delta>0);
                        assertEquals(0,delta%(codec.clockRate()/50));
                    }
                    last=stamp;
                    var samples=peer.decode(Arrays.copyOfRange(received.getData(),12,received.getLength()));
                    assertNotNull(samples);
                    if(power(samples)>500) count++;
                }
                // 宽带参考通道全为零。高频必须从独立副本到达，不能通过窄带二次升采样蒙混过关。
                assertTrue(count>=4, "有效原声帧 "+count);
                if (codec==Codec.OPUS)report(control,session,addr,port,ssrc);
                session.advanceGeneration(2);
                assertFalse(session.offerWide(1,reference,null,tx::countDown,true));
            } finally {runtime.stop();meter.close();}
        }
    }

    private static void report(DatagramSocket socket, MediaSessionPort session,InetAddress addr,int port,int ssrc) throws Exception {
        var rr=ByteBuffer.allocate(48);
        rr.putInt(0x81c90007).putInt(55).putInt(ssrc).putInt(0x20000001).putInt(180)
                .putInt(50).putInt(0).putInt(0);
        rr.putInt(0x81ca0003).putInt(55).put((byte)1).put((byte)4).putInt(0x74657374).putShort((short)0);
        for(int i=0;i<10 && session.audioMetrics().get("rtcpReports")==0;i++) {
            socket.send(new DatagramPacket(rr.array(),48,addr,port+1));
            Thread.sleep(40);
        }
        assertTrue(session.audioMetrics().get("rtcpReports")>0,session.audioMetrics().toString());
        assertEquals(10,session.audioMetrics().get("remoteLossPct"));
    }
    private static byte[] signal(Codec codec) {
        var out=ByteBuffer.allocate(codec.pcmRate()/25).order(ByteOrder.LITTLE_ENDIAN);
        int hz=codec==Codec.G729?450:5100;
        for(int i=0;i<codec.pcmRate()/50;i++)
            out.putShort((short)(12000*Math.sin(Math.TAU*hz*i/codec.pcmRate())));
        return out.array();
    }
    private static double power(short[] data){
        double e=0;
        for(short v:data)e+=(double)v*v;
        return Math.sqrt(e/data.length);
    }
    private static double power(byte[] data){
        var samples=new short[data.length/2];
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
        return power(samples);
    }
}
