package org.thehill.hill175.blueprint;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

class BranchWriterTest {
    private static final Logger LOGGER = Logger.getLogger("BranchWriterTest");

    /** Records what was written; the write of {@code blockedKey} waits until {@link #release()}. */
    private static final class Recorder implements BranchWriter.Sink<String, Integer> {
        final List<String> written = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final String blockedKey;

        Recorder(String blockedKey) { this.blockedKey = blockedKey; }

        @Override
        public void write(String key, Integer state) throws IOException {
            if (key.equals(blockedKey)) {
                started.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            written.add(key + "=" + state);
        }

        void release() { release.countDown(); }
    }

    private static BranchWriter<String, Integer> writerFor(BranchWriter.Sink<String, Integer> sink) {
        return new BranchWriter<>("test-journal", LOGGER, sink, (key, error) -> { });
    }

    @Test
    void onlyTheNewestStateOfABusyKeyIsWritten() throws Exception {
        Recorder recorder = new Recorder("a");
        BranchWriter<String, Integer> writer = writerFor(recorder);

        writer.submit("a", 1);
        assertTrue(recorder.started.await(10, TimeUnit.SECONDS));
        writer.submit("a", 2);
        writer.submit("a", 3);
        recorder.release();

        assertTrue(writer.flush(10_000));
        assertEquals(List.of("a=1", "a=3"), recorder.written);
        writer.close();
    }

    @Test
    void keysAreWrittenInTheOrderTheyFirstBecameDirty() throws Exception {
        Recorder recorder = new Recorder("x");
        BranchWriter<String, Integer> writer = writerFor(recorder);

        writer.submit("x", 0);
        assertTrue(recorder.started.await(10, TimeUnit.SECONDS));
        writer.submit("a", 1);
        writer.submit("b", 1);
        writer.submit("c", 1);
        writer.submit("a", 2);
        recorder.release();

        assertTrue(writer.flush(10_000));
        assertEquals(List.of("x=0", "a=2", "b=1", "c=1"), recorder.written);
        writer.close();
    }

    @Test
    void nothingIsWrittenWhileABackupHoldsTheGate() throws Exception {
        Recorder recorder = new Recorder("none");
        BranchWriter<String, Integer> writer = writerFor(recorder);

        writer.exclusive(() -> {
            writer.submit("a", 1);
            Thread.sleep(200);
            assertTrue(recorder.written.isEmpty(), "No journal changes while the folder is being copied.");
            return null;
        });

        assertTrue(writer.flush(10_000));
        assertEquals(List.of("a=1"), recorder.written);
        writer.close();
    }

    @Test
    void closingWritesEverythingStillWaiting() {
        Recorder recorder = new Recorder("none");
        BranchWriter<String, Integer> writer = writerFor(recorder);
        for (int key = 0; key < 20; key++) writer.submit("k" + key, key);

        writer.close();

        assertEquals(20, recorder.written.size());
    }

    @Test
    void aSubmitAfterClosingIsWrittenOnTheCallingThread() {
        Recorder recorder = new Recorder("none");
        BranchWriter<String, Integer> writer = writerFor(recorder);
        writer.close();

        writer.submit("late", 7);

        assertEquals(List.of("late=7"), recorder.written);
    }

    @Test
    void aJournalThatCannotBeWrittenIsRetriedThenReported() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch reported = new CountDownLatch(1);
        List<String> failedKeys = Collections.synchronizedList(new ArrayList<>());
        BranchWriter<String, Integer> writer = new BranchWriter<>("test-journal", LOGGER, (key, state) -> {
            attempts.incrementAndGet();
            throw new IOException("disk full");
        }, (key, error) -> { failedKeys.add(key); reported.countDown(); });

        writer.submit("a", 1);

        assertTrue(reported.await(10, TimeUnit.SECONDS));
        assertEquals(3, attempts.get());
        assertEquals(List.of("a"), failedKeys);
        writer.close();
    }
}
