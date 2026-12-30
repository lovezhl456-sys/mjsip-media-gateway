package com.remond.speechgateway.provider.atd.inference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.atd.inference.AcousticInference.Cancellation;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LoopbackInferenceTest {
    @Test void cancellationBeforeRegistrationNeverStartsIoOrLeaksIntoReusedWorker() throws Exception {
        Cancellation old = new Cancellation();
        old.cancel();
        old.run(() -> assertThrows(InterruptedIOException.class, () -> Cancellation.attach(() -> {})));
        assertNull(Cancellation.attach(() -> {}));
        Cancellation next = new Cancellation();
        Runnable abort = () -> {};
        next.run(() -> {
            Cancellation owner = assertDoesNotThrow(() -> Cancellation.attach(abort));
            assertSame(next, owner);
            owner.detach(abort);
            Runnable following = () -> {};
            assertSame(next, assertDoesNotThrow(() -> Cancellation.attach(following)));
            owner.detach(following);
        });
        next.cancel();
    }

    @Test void abortRunsOutsideTheCallEventLoop() throws Exception {
        Cancellation active = new Cancellation();
        var called = new CountDownLatch(1);
        var closer = new AtomicReference<Thread>();
        active.run(() -> assertDoesNotThrow(() -> Cancellation.attach(() -> {
            closer.set(Thread.currentThread());
            called.countDown();
        })));
        active.cancel();
        assertTrue(called.await(2, TimeUnit.SECONDS));
        assertNotSame(Thread.currentThread(), closer.get());
    }

    @Test void abortInterruptsBodyReadAfterTtsHeadersWithoutWaitingForTheRestOfTheAudio() throws Exception {
        var partial = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tts", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, 640);
                exchange.getResponseBody().write(new byte[320]);
                exchange.getResponseBody().flush();
                partial.countDown();
                release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        var worker = Executors.newSingleThreadExecutor();
        var ticket = new Cancellation();
        try (var client = new LoopbackInference(server.getAddress().getPort(), new ObjectMapper())) {
            var job = worker.submit(() -> ticket.run(() -> assertThrows(IOException.class,
                    () -> client.synthesize("请稍等", "zh", 1.0))));
            assertTrue(partial.await(3, TimeUnit.SECONDS));
            ticket.cancel();
            job.get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            server.stop(0);
            worker.shutdownNow();
        }
    }
}
