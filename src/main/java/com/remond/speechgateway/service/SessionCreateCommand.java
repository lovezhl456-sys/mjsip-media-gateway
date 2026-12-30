package com.remond.speechgateway.service;

import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.domain.Codec;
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
        String pairing) {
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
