package com.remond.speechgateway.domain;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

public record SessionSnapshot(
        String id,
        @JsonProperty("call_id") String callId,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("called_number") String calledNumber,
        String state,
        String codec,
        @JsonProperty("local_rtp_address") String localRtpAddress,
        @JsonProperty("remote_rtp_address") String remoteRtpAddress,
        @JsonProperty("model_sample_rate") int modelSampleRate,
        long generation,
        @JsonProperty("media_client_attached") boolean mediaClientAttached,
        @JsonProperty("speech_status") SpeechStatus speechStatus,
        @JsonProperty("created_at") Instant createdAt) {
}
