package com.remond.speechgateway.provider.atd;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OnsetTimerTest {
    @Test void replacedWaiterCannotPublishAndDeadlineDoesNotBlockTheCallLoop() throws Exception {
        try (var rescue=Executors.newSingleThreadScheduledExecutor();var timer=new OnsetTimer(rescue)) {
            var old=new AtomicInteger();
            var fired=new CompletableFuture<Long>();
            timer.after(1500,old::incrementAndGet);
            long start=System.nanoTime();
            timer.after(20,()->fired.complete(System.nanoTime()));
            assertTrue(fired.get(3,TimeUnit.SECONDS)-start>=20_000_000L);
            assertEquals(0,old.get());
        }
    }

    @Test void aCallbackCanArmTheLastFrameWithoutSharingTheOriginalDeadline() throws Exception {
        try (var rescue=Executors.newSingleThreadScheduledExecutor();var timer=new OnsetTimer(rescue)) {
            var done=new CountDownLatch(2);
            timer.after(20,()->{
                done.countDown();
                timer.after(20,done::countDown);
            });
            assertTrue(done.await(3,TimeUnit.SECONDS));
        }
    }

    @Test void closingOrReplacingATurnInterruptsTheWaitAndDoesNotRearm() throws Exception {
        try (var rescue=Executors.newSingleThreadScheduledExecutor()) {
            var timer=new OnsetTimer(rescue);
            var fired=new CountDownLatch(1);
            timer.after(500,fired::countDown);
            timer.cancel();
            timer.after(500,fired::countDown);
            timer.close();
            timer.close();
            timer.after(1,fired::countDown);
            assertFalse(fired.await(550,TimeUnit.MILLISECONDS));
        }
    }
}
