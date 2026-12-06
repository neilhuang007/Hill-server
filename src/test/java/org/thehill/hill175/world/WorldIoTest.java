package org.thehill.hill175.world;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorldIoTest {
    @Test
    void runsJobsOneAtATimeInSubmissionOrderOffTheCallingThread() throws Exception {
        WorldIo io = new WorldIo("hill175-world-io-test");
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        futures.add(io.submit(() -> {
            release.await(5, TimeUnit.SECONDS);
            order.add(1);
            threads.add(Thread.currentThread().getName());
            return null;
        }));
        for (int index = 2; index <= 4; index++) {
            int number = index;
            futures.add(io.submit(() -> {
                order.add(number);
                return null;
            }));
        }

        assertTrue(order.isEmpty(), "later jobs wait for the first");
        release.countDown();
        for (CompletableFuture<Void> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }

        assertEquals(List.of(1, 2, 3, 4), order);
        assertNotEquals(Thread.currentThread().getName(), threads.getFirst());
        assertEquals("hill175-world-io-test", threads.getFirst());
        io.shutdown(1_000L, Logger.getAnonymousLogger());
    }

    @Test
    void reportsAJobFailureThroughItsFuture() {
        WorldIo io = new WorldIo("hill175-world-io-test");
        CompletableFuture<Void> future = io.submit(() -> {
            throw new java.io.IOException("disk full");
        });

        ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
        io.shutdown(1_000L, Logger.getAnonymousLogger());
    }

    @Test
    void refusesNewJobsOnceShuttingDown() {
        WorldIo io = new WorldIo("hill175-world-io-test");
        io.shutdown(1_000L, Logger.getAnonymousLogger());

        CompletableFuture<Void> future = io.submit(() -> null);

        assertTrue(io.isShuttingDown());
        ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
    }
}
