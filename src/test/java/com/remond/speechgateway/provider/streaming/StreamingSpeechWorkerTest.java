package com.remond.speechgateway.provider.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class StreamingSpeechWorkerTest {
    @Test
    void saturatedRecognitionOpeningsDoNotBlockSynthesisOrCleanupAndCancelledOpeningsFreeCapacity() throws Exception {
        var asr = URI.create("ws://127.0.0.1:1/asr");
        var tts = URI.create("ws://127.0.0.1:1/tts");
        var http = URI.create("http://127.0.0.1:1");
        var settings = new StreamingSpeechSettings(asr, "12345", "asr-id", "asr-key", tts, http,
                "tts-app", "tts-id", "tts-key", "voice", http, null);
        var meters = new SimpleMeterRegistry();
        var started = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var pending = new ArrayList<Future<?>>();
        var service = new StreamingResources(settings, HttpClient.newHttpClient(), new ObjectMapper(), meters, false, null);
        try {
            for (int index = 0; index < 16; index++) {
                service.openRecognition(() -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException cancelled) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(started.await(3, TimeUnit.SECONDS));
            for (int index = 0; index < 64; index++) {
                pending.add(service.openRecognition(() -> {}));
            }
            var asrQueue = meters.get("speech.gateway.streaming.sdk.queued").tag("stage", "asr_open").gauge();
            assertEquals(64, asrQueue.value());
            assertThrows(RejectedExecutionException.class, () -> service.openRecognition(() -> {}));

            service.openSynthesis(() -> {}).get(3, TimeUnit.SECONDS);
            service.stopRecognition(stopped::countDown);
            assertTrue(stopped.await(3, TimeUnit.SECONDS));
            assertEquals(64, asrQueue.value());

            pending.forEach(task -> assertTrue(task.cancel(true)));
            assertEquals(0, asrQueue.value());
            var newCall = service.openRecognition(() -> {});
            release.countDown();
            newCall.get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            service.close();
        }
    }
}
