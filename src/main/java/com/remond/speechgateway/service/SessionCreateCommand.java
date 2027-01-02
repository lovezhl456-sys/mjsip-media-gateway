package com.remond.speechgateway.service;

import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.media.WsRtpMediaSession;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.config.MediaPolicySource;
import com.remond.speechgateway.domain.TranslationLanguages;

public record SessionCreateCommand(
        String sessionId,
        String callId,
        String remoteRtpAddress,
        Codec codec,
        int modelSampleRate,
        String remoteSdp,
        TranslationLanguages translationLanguages,
        String calledNumber,
        boolean uplinkDenoise,
        WebRtcOffer webRtc,
        boolean recordPeer,
        String pairing,
        WsRtpMediaSession webSocket, MediaPolicySource.Selection mediaPolicy) {

    /** 由已选路由确定，与连接使用的媒体传输分开。 */
    public record SpeechRoute(String number, int sampleRate, TranslationLanguages languages, boolean denoise) {}

    /** 手工会话仅接受已校验的 RTP 端点。 */
    public static SessionCreateCommand manual(String sessionId, String callId, SdpMediaOfferBuilder.RemoteRtp remote,
                                               Codec codec, int sampleRate, Integer telephonePt) {
        String description = SdpMediaOfferBuilder.build(remote, codec, telephonePt);
        return new SessionCreateCommand(sessionId, callId, remote.toString(), codec, sampleRate, description);
    }

    public static SessionCreateCommand sip(String sessionId, String callId, SdpMediaOfferBuilder.RemoteRtp remote,
                                           Codec codec, String description, SpeechRoute route) {
        return new SessionCreateCommand(sessionId, callId, remote.toString(), codec, route.sampleRate(), description,
                route.languages(), route.number(), route.denoise());
    }

    /** 传输端点和 SDP 来自同一份握手。网页直拨不参与媒体对端接管。 */
    public static SessionCreateCommand webSocket(String callId, WsRtpMediaSession media, SpeechRoute route) {
        var codec = media.offer().payloadType() == 0 ? Codec.PCMU : Codec.PCMA;
        return new SessionCreateCommand(null, callId, media.localRtpAddress(), codec, route.sampleRate(),
                media.offer().description(), route.languages(), route.number(), route.denoise(), null, false, null, media);
    }

    public static SessionCreateCommand webRtc(String sessionId, String callId, WebRtcOffer offer,
                                              SpeechRoute route, boolean recordPeer, String pairing) {
        return new SessionCreateCommand(sessionId, callId, "webrtc:127.0.0.1", Codec.parse(offer.codec()),
                route.sampleRate(), offer.codecView(), route.languages(), route.number(), route.denoise(),
                offer, recordPeer, pairing);
    }

    public SessionCreateCommand(String sessionId,String callId,String remoteRtpAddress,Codec codec,
            int modelSampleRate,String remoteSdp,TranslationLanguages translationLanguages,String calledNumber,
            boolean uplinkDenoise,WebRtcOffer webRtc,boolean recordPeer,String pairing,WsRtpMediaSession webSocket) {
        this(sessionId,callId,remoteRtpAddress,codec,modelSampleRate,remoteSdp,translationLanguages,calledNumber,
                uplinkDenoise,webRtc,recordPeer,pairing,webSocket,null);
    }

    public SessionCreateCommand withPolicy(MediaPolicySource.Selection selected) {
        return new SessionCreateCommand(sessionId,callId,remoteRtpAddress,codec,modelSampleRate,remoteSdp,
                translationLanguages,calledNumber,uplinkDenoise,webRtc,recordPeer,pairing,webSocket,selected);
    }

    public SessionCreateCommand {
        if (webSocket != null && (webRtc != null || pairing != null || recordPeer
                || !webSocket.localRtpAddress().equals(remoteRtpAddress)
                || !webSocket.offer().description().equals(remoteSdp)
                || webSocket.offer().payloadType() != codec.payloadType())) {
            throw new IllegalArgumentException("WS 与 UDP、WebRTC 传输不能混用");
        }
    }

    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp, TranslationLanguages languages,
            String calledNumber, boolean uplinkDenoise, WebRtcOffer webRtc, boolean recordPeer, String pairing) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, languages,
                calledNumber, uplinkDenoise, webRtc, recordPeer, pairing, null);
    }
    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp, TranslationLanguages languages,
            String calledNumber, boolean uplinkDenoise, WebRtcOffer webRtc, boolean recordPeer) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, languages,
                calledNumber, uplinkDenoise, webRtc, recordPeer, null);
    }

    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp, TranslationLanguages languages,
            String calledNumber, boolean uplinkDenoise, WebRtcOffer webRtc) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, languages,
                calledNumber, uplinkDenoise, webRtc, false);
    }

    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp, TranslationLanguages languages,
            String calledNumber, boolean uplinkDenoise) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, languages,
                calledNumber, uplinkDenoise, null);
    }

    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp, TranslationLanguages languages, String calledNumber) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, languages, calledNumber, false);
    }

    public SessionCreateCommand(String sessionId, String callId, String remoteRtpAddress,
            Codec codec, int modelSampleRate, String remoteSdp) {
        this(sessionId, callId, remoteRtpAddress, codec, modelSampleRate, remoteSdp, null, null);
    }
}
