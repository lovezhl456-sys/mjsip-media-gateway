package com.remond.speechgateway.provider.streaming;

import com.alibaba.nls.client.protocol.Constant;
import com.alibaba.nls.client.protocol.NlsClient;
import com.alibaba.nls.client.protocol.OutputFormatEnum;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizer;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizerListener;
import com.alibaba.nls.client.protocol.tts.SpeechSynthesizerResponse;
import com.alibaba.nls.client.transport.Connection;
import com.alibaba.nls.client.transport.ConnectionListener;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.voice.trace.VoiceTrace;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Ordinary Alibaba NLS synthesis in the same telephone PCM format as streaming cascade. */
public final class AlibabaPcmSpeech implements AutoCloseable {
    public static final int RATE = StreamingSpeechCall.RATE;
    private static final int MAX_PCM_BYTES = RATE * 2 * 20;
    private final StreamingSpeechSettings settings;
    private final HttpClient http;
    private final NlsTokenCache tokens;

    public AlibabaPcmSpeech(StreamingSpeechSettings settings, HttpClient http, ObjectMapper json, Executor tokenWorker) {
        settings.validateTts();
        this.settings = settings;
        this.http = http;
        this.tokens = new NlsTokenCache(settings, json, tokenWorker);
    }

    public byte[] synthesize(String text) throws Exception {
        return synthesize(text, VoiceTrace.NOOP, 0);
    }

    public byte[] synthesize(String text, VoiceTrace.Call timing, long generation) throws Exception {
        var synthesis = new Sentence(timing, generation);
        boolean succeeded = false;
        try {
            String token = tokens.get().get(6, TimeUnit.SECONDS);
            var sdk = new SpeechSynthesizer(synthesis.transport, token, synthesis.listener);
            sdk.setAppKey(settings.aliyunAppKey());
            sdk.setVoice(settings.aliyunVoice());
            sdk.setFormat(OutputFormatEnum.PCM);
            sdk.setSampleRate(RATE);
            sdk.setText(text);
            synchronized (synthesis.listener) {
                sdk.start();
                synthesis.taskId = sdk.getTaskId();
            }
            byte[] pcm = synthesis.result.get(settings.aliyunSynthesisTimeoutMs(), TimeUnit.MILLISECONDS);
            succeeded = true;
            return pcm;
        } finally {
            timing.elapsed("tts.live_client_synthesis", generation, synthesis.startedAt, succeeded);
            synthesis.connection.close();
        }
    }

    @Override
    public void close() {
        tokens.close();
    }

    private static IOException failed() {
        return new IOException("Alibaba TTS synthesis failed");
    }

    private final class Sentence {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        private String taskId;
        private final VoiceTrace.Call timing;
        private final long generation;
        private final long startedAt = System.nanoTime();

        private Sentence(VoiceTrace.Call timing, long generation) {
            this.timing = timing;
            this.generation = generation;
        }
        private final SpeechSynthesizerListener listener = new SpeechSynthesizerListener() {
            @Override
            public void onMessage(ByteBuffer message) {
                if (result.isDone()) {
                    return;
                }
                if (message.remaining() > MAX_PCM_BYTES - pcm.size()) {
                    result.completeExceptionally(failed());
                    return;
                }
                byte[] chunk = new byte[message.remaining()];
                message.get(chunk);
                if (pcm.size() == 0 && chunk.length > 0) {
                    timing.elapsed("tts.client_first_pcm", generation, startedAt, true);
                }
                pcm.writeBytes(chunk);
            }

            @Override
            public void onComplete(SpeechSynthesizerResponse response) {
                if (response.getStatus() == 20000000 && response.getTaskId().equals(taskId)
                        && pcm.size() > 0 && pcm.size() % 2 == 0) {
                    result.complete(pcm.toByteArray());
                } else {
                    result.completeExceptionally(failed());
                }
            }

            @Override
            public void onFail(SpeechSynthesizerResponse response) {
                result.completeExceptionally(failed());
            }
        };
        private final SdkConnection connection = new SdkConnection(false, () -> {}, event -> {
            synchronized (listener) {
                listener.onMessage(event);
            }
        }, listener::onMessage, (code, reason) -> result.completeExceptionally(failed()));
        private final NlsClient transport = new NlsClient() {
            @Override
            public Connection connect(String token, ConnectionListener events) throws Exception {
                connection.connect(http, settings.aliyunUrl(),
                        timing.localHeaders(settings.aliyunUrl(), Map.of(Constant.HEADER_TOKEN, token), generation));
                return connection;
            }
        };
    }
}
