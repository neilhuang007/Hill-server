package org.thehill.hill175.data;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoalescingWriterTest {
    private static final long LONG_DELAY_MILLIS = 60_000L;
    private final Logger quiet = Logger.getAnonymousLogger();

    @Test
    void submitReturnsBeforeTheSinkRunsAndOnlyTheNewestValuePerKeyIsWritten() {
        List<String> written = Collections.synchronizedList(new ArrayList<>());
        var writer = new CoalescingWriter<String, Integer>("test-writer", quiet,
                (key, value) -> written.add(key + "=" + value), LONG_DELAY_MILLIS, 10);

        for (int value = 1; value <= 100; value++) {
            writer.submit("a", value);
        }

        assertTrue(written.isEmpty(), "nothing is written inside the coalescing window");
        assertTrue(writer.hasUnwritten("a"));
        assertTrue(writer.flush(5_000));
        assertEquals(List.of("a=100"), written);
        assertEquals(1, writer.completedWrites());
        assertFalse(writer.hasUnwritten("a"));
    }

    @Test
    void keysAreWrittenInTheOrderTheyFirstBecameDirty() {
        List<String> written = Collections.synchronizedList(new ArrayList<>());
        var writer = new CoalescingWriter<String, Integer>("test-writer", quiet,
                (key, value) -> written.add(key + "=" + value), LONG_DELAY_MILLIS, 10);

        writer.submit("first", 1);
        writer.submit("second", 1);
        writer.submit("first", 2);
        writer.submit("third", 1);

        assertTrue(writer.flush(5_000));
        assertEquals(List.of("first=2", "second=1", "third=1"), written);
    }

    @Test
    void writesAreNotLostWhenAValueIsSubmittedWhileAnEarlierOneIsBeingWritten() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Integer> written = Collections.synchronizedList(new ArrayList<>());
        var writer = new CoalescingWriter<String, Integer>("test-writer", quiet, (key, value) -> {
            started.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException exception) {
                throw new IOException(exception);
            }
            written.add(value);
        }, 0, 10);

        writer.submit("a", 1);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        writer.submit("a", 2);
        assertTrue(writer.hasUnwritten("a"));
        release.countDown();

        assertTrue(writer.flush(5_000));
        assertEquals(List.of(1, 2), written, "the in flight value finishes, then the newer one is written after it");
    }

    @Test
    void failedWritesAreLoggedAndRetriedUntilTheySucceed() {
        AtomicInteger attempts = new AtomicInteger();
        List<Integer> written = Collections.synchronizedList(new ArrayList<>());
        var writer = new CoalescingWriter<String, Integer>("test-writer", quiet, (key, value) -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IOException("disk unavailable");
            }
            written.add(value);
        }, 0, 200);

        writer.submit("a", 7);

        assertFalse(writer.flush(5_000), "a failing write is reported to the waiter instead of hanging");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (written.isEmpty() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(List.of(7), written);
        assertTrue(attempts.get() >= 3);
        assertTrue(writer.flush(5_000));
    }

    @Test
    void closeFlushesThenLaterSubmissionsAreWrittenOnTheCallingThread() {
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        List<Integer> written = Collections.synchronizedList(new ArrayList<>());
        var writer = new CoalescingWriter<String, Integer>("test-writer", quiet, (key, value) -> {
            threads.add(Thread.currentThread().getName());
            written.add(value);
        }, LONG_DELAY_MILLIS, 10);

        writer.submit("a", 1);
        assertTrue(writer.close(5_000));
        writer.submit("a", 2);

        assertEquals(List.of(1, 2), written);
        assertEquals("test-writer", threads.get(0));
        assertEquals(Thread.currentThread().getName(), threads.get(1));
    }

    @Test
    void theWorkerThreadExitsWhenThereIsNothingLeftToWrite() throws Exception {
        var writer = new CoalescingWriter<String, Integer>("idle-exit-writer", quiet, (key, value) -> { }, 0, 10);

        writer.submit("a", 1);
        assertTrue(writer.flush(5_000));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (hasThread("idle-exit-writer") && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertFalse(hasThread("idle-exit-writer"));
        writer.submit("a", 2);
        assertTrue(writer.flush(5_000), "a new worker starts on demand");
        assertNotEquals(0, writer.completedWrites());
    }

    private static boolean hasThread(String name) {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals(name) && thread.isAlive());
    }
}
