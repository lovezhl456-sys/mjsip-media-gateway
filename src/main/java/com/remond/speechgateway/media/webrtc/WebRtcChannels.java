package com.remond.speechgateway.media.webrtc;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.bouncycastle.crypto.tls.Certificate;
import org.bouncycastle.crypto.tls.ProtocolVersion;
import org.restcomm.media.core.component.dsp.DspFactoryImpl;
import org.restcomm.media.core.network.deprecated.UdpManager;
import org.restcomm.media.core.rtp.ChannelsManager;
import org.restcomm.media.core.rtp.channels.AudioChannel;
import org.restcomm.media.core.rtp.channels.MediaChannelProvider;
import org.restcomm.media.core.rtp.crypto.AlgorithmCertificate;
import org.restcomm.media.core.rtp.crypto.CipherSuite;
import org.restcomm.media.core.rtp.crypto.DtlsSrtpServer;
import org.restcomm.media.core.rtp.crypto.DtlsSrtpServerProvider;
import org.restcomm.media.core.sdp.format.AVProfile;
import org.restcomm.media.core.sdp.format.RTPFormats;

import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每通独立校验 DTLS 身份。端口池、调度器及媒体生命周期归 MediaCoreRuntime 所有。 */
public final class WebRtcChannels {
    private static final Logger LOGGER = LoggerFactory.getLogger(WebRtcChannels.class);
    private WebRtcChannels() {}

    // 证书由启动器临时生成。浏览器证书必须与本通 SDP 指纹一致。
    private static DtlsSrtpServerProvider identity(WebRtcOffer offer) {
        var version=ProtocolVersion.DTLSv12;
        var suites=new CipherSuite[]{CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256};
        String certificate = offer.certificate(), key = offer.privateKey();
        return new DtlsSrtpServerProvider(version,version,suites,certificate,key,AlgorithmCertificate.ECDSA) {
            @Override public DtlsSrtpServer provide() {
                return new DtlsSrtpServer(version,version,suites,new String[]{certificate},key,AlgorithmCertificate.ECDSA) {
                    @Override public void notifyClientCertificate(Certificate chain) throws IOException {
                        if (chain==null || chain.isEmpty()) throw new IOException("missing peer certificate");
                        try {
                            byte[] cert=chain.getCertificateAt(0).getEncoded();
                            byte[] actual=MessageDigest.getInstance("SHA-256").digest(cert);
                            if (!MessageDigest.isEqual(actual,HexFormat.ofDelimiter(":").parseHex(offer.fingerprint())))
                                throw new IOException("peer fingerprint mismatch");
                            LOGGER.debug("WebRTC peer certificate verified");
                        } catch (NoSuchAlgorithmException e) {throw new IOException(e);}
                    }
                };
            }
        };
    }

    public static AudioChannel create(WebRtcOffer offer, UdpManager udp,
            PriorityQueueScheduler scheduler, int jitterBufferMs) {
        var formats=new RTPFormats(2);
        formats.add(AVProfile.audio.find(offer.format().codec().payloadType()).clone());
        if (offer.eventPt() != null) formats.add(AVProfile.audio.find(AVProfile.telephoneEventsID).clone());
        var dsp = new DspFactoryImpl();
        dsp.addCodec(org.restcomm.media.core.codec.g711.ulaw.Encoder.class.getName());
        dsp.addCodec(org.restcomm.media.core.codec.g711.alaw.Decoder.class.getName());
        dsp.addCodec(org.restcomm.media.core.codec.g711.alaw.Encoder.class.getName());
        dsp.addCodec(org.restcomm.media.core.codec.g711.ulaw.Decoder.class.getName());
        var manager=new ChannelsManager(udp,formats,identity(offer));
        manager.setScheduler(scheduler);
        manager.setJitterBufferSize(jitterBufferMs);
        return new MediaChannelProvider(manager, dsp).provideAudioChannel();
    }
}
