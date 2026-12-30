package com.remond.speechgateway.provider;

import java.util.function.Consumer;

public interface TtsProvider {

    void synthesize(TtsRequest request, Consumer<TtsChunk> output);

    void cancel(String sessionId, long generation);

    record TtsRequest(String sessionId, long generation, String text, int sampleRate) {
    }

    record TtsChunk(String sessionId, long generation, int sampleRate, byte[] pcm16le, boolean end) {
        public TtsChunk {
            pcm16le = pcm16le.clone();
        }

        @Override
        public byte[] pcm16le() {
            return pcm16le.clone();
        }
    }
}
