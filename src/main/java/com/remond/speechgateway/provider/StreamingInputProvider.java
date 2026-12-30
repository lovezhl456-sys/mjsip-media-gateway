package com.remond.speechgateway.provider;

import com.remond.speechgateway.media.PcmPacket;

public interface StreamingInputProvider {

    default void open(String sessionId, int sampleRate) {
    }

    void accept(String sessionId, long generation, PcmPacket packet);

    default void interrupt(String sessionId, long generation, String reason) {
    }

    default void close(String sessionId) {
    }
}
