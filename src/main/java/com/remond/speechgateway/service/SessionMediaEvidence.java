package com.remond.speechgateway.service;

import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.media.MediaSessionPort;
import java.util.LinkedHashMap;
import java.util.Map;

/** 单通边界计数。入队不代表已发送，收包数和队列拒收均不能推算对端丢包率。 */
final class SessionMediaEvidence {
    private final CallJournal journal;
    private long received=-1, uplink, rejected, queued, queueRejected;

    SessionMediaEvidence(CallJournal journal) { this.journal=journal; }

    // 由 GatewaySession 的 generationLock 串行调用，媒体回调不写日志或分配事件对象。
    void uplinkFrame(boolean accepted) {
        uplink++;
        if (!accepted) rejected++;
    }

    void modelFrame(boolean accepted) {
        if (accepted) queued++; else queueRejected++;
    }

    void audio(Map<String,Long> metrics,Map<String,Long> acoustic) {
        if (!acoustic.isEmpty()) journal.event("acoustic_quality",0,-1,"",acoustic);
        if (!metrics.isEmpty()) journal.event("audio_quality",0,-1,"",metrics);
    }

    static boolean hasSpeech(byte[] pcm) {
        for (int i = 0; i + 1 < pcm.length; i += 8) {
            if (Math.abs((short) ((pcm[i] & 255) | (pcm[i + 1] << 8))) >= 350) {
                return true;
            }
        }
        return false;
    }

    void capture(MediaSessionPort media) {
        try { received=media.receivedRtpPackets(); }
        catch (RuntimeException unavailable) { received=-1; }
    }

    void openFailed(MediaSessionPort media) {
        journal.event("failed",0,-1,"",Map.of("stage","backend","reason","setup_failed"));
        capture(media);
        publish();
    }

    // 收包数必须在媒体释放前取值。业务清理时回调已经结束，后端尚未关闭日志。
    void publish() {
        var data=new LinkedHashMap<String,Long>();
        if (received>=0) data.put("rtpReceived",received);
        data.put("uplinkFrames",uplink);
        data.put("uplinkRejected",rejected);
        data.put("modelFramesQueued",queued);
        data.put("modelFramesRejected",queueRejected);
        journal.event("media_summary",0,-1,"",data);
    }
}
