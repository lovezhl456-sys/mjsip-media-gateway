package com.remond.speechgateway.media;

import com.remond.speechgateway.media.webrtc.WebRtcOffer;
import com.remond.speechgateway.config.MediaPolicy;
import java.util.Objects;

public record MediaSessionSpec(String sessionId, String remoteSdp, int outboundQueueFrames, WebRtcOffer webRtc,
        boolean browserRecording, RecordingLeg recordingLeg, Integer jitterMs, MediaPolicy policy) {
    public MediaSessionSpec(String id,String remote,int frames,WebRtcOffer rtc,boolean record,RecordingLeg leg,Integer ms) {
        this(id,remote,frames,rtc,record,leg,ms,null);
    }
    public MediaSessionSpec(String id,String remote,int frames,WebRtcOffer rtc,boolean record,RecordingLeg leg) {
        this(id,remote,frames,rtc,record,leg,null);
    }
    public enum RecordingLeg { SINGLE, PRIMARY, STANDBY }

    public MediaSessionSpec(String sessionId, String remoteSdp, int outboundQueueFrames, WebRtcOffer webRtc,
            boolean browserRecording) {
        this(sessionId, remoteSdp, outboundQueueFrames, webRtc, browserRecording, RecordingLeg.SINGLE);
    }

    public MediaSessionSpec(String sessionId, String remoteSdp, int outboundQueueFrames, WebRtcOffer webRtc) {
        this(sessionId, remoteSdp, outboundQueueFrames, webRtc, false);
    }
    public MediaSessionSpec(String sessionId, String remoteSdp, int outboundQueueFrames) {
        this(sessionId, remoteSdp, outboundQueueFrames, null);
    }

    public MediaSessionSpec {
        if (policy==null) policy=MediaPolicy.INHERIT.resolve(webRtc==null?"udp":"webrtc",
                com.remond.speechgateway.media.dsp.NativeMedia.available(),
                com.remond.speechgateway.media.dsp.NativeMedia.extended());
        if (jitterMs!=null && (jitterMs<0 || jitterMs>com.remond.speechgateway.config.BufferPolicy.LIMIT))
            throw new IllegalArgumentException("媒体缓冲超出队列容量");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(recordingLeg, "recordingLeg");
        Objects.requireNonNull(remoteSdp, "remoteSdp");
        if (browserRecording && (webRtc == null || !sessionId.matches("probe-[a-f0-9]{32}"))) {
            throw new IllegalArgumentException("Browser recording requires WebRTC and a valid probe");
        }
        if (sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        if (outboundQueueFrames < 1) {
            throw new IllegalArgumentException("outboundQueueFrames 必须大于 0");
        }
    }
}
