package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Writes campus journals on one background thread so the server thread never waits for a disk sync. Only the
 * newest state of each key is written (older unwritten states are replaced), keys are written in the order they
 * first became dirty, and the thread exists only while there is something to write. {@link #exclusive} lets a
 * backup copy the journal folder while no write is in flight. After {@link #close()} writes happen directly on
 * the caller so nothing submitted during shutdown is lost.
 */
final class BranchWriter<K, S> implements AutoCloseable {
    @FunctionalInterface
    interface Sink<K, S> {
        void write(K key, S state) throws IOException;
    }

    private static final int ATTEMPTS = 3;
    private final Sink<K, S> sink;
    private final BiConsumer<K, IOException> failure;
    private final Logger logger;
    private final Object monitor = new Object();
    private final ReentrantLock gate = new ReentrantLock();
    private final Map<K, S> pending = new LinkedHashMap<>();
    private final ExecutorService executor;
    private boolean scheduled;
    private boolean writing;
    private boolean closed;

    BranchWriter(String threadName, Logger logger, Sink<K, S> sink, BiConsumer<K, IOException> failure) {
        this.sink = sink;
        this.failure = failure;
        this.logger = logger;
        this.executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Queues the newest state for a key. Never blocks on disk unless the writer is already closed. */
    void submit(K key, S state) {
        synchronized (monitor) {
            if (!closed) {
                pending.put(key, state);
                if (!scheduled) {
                    scheduled = true;
                    executor.execute(this::drain);
                }
                return;
            }
        }
        write(key, state);
    }

    /** Runs the task while no write is in flight and none starts. Never call this from the server thread. */
    <T> T exclusive(Callable<T> task) throws Exception {
        gate.lock();
        try { return task.call(); }
        finally { gate.unlock(); }
    }

    int pending() {
        synchronized (monitor) { return pending.size() + (writing ? 1 : 0); }
    }

    /** Blocks until everything submitted so far is on disk, or the timeout passes. */
    boolean flush(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        synchronized (monitor) {
            while (!pending.isEmpty() || writing) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) return false;
                try { monitor.wait(Math.min(remaining, 50L)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            }
            return true;
        }
    }

    private void drain() {
        while (true) {
            Map.Entry<K, S> next;
            synchronized (monitor) {
                var iterator = pending.entrySet().iterator();
                if (!iterator.hasNext()) { scheduled = false; monitor.notifyAll(); return; }
                var first = iterator.next();
                next = Map.entry(first.getKey(), first.getValue());
                iterator.remove();
                writing = true;
            }
            try { write(next.getKey(), next.getValue()); }
            finally {
                synchronized (monitor) { writing = false; monitor.notifyAll(); }
            }
        }
    }

    private void write(K key, S state) {
        gate.lock();
        try {
            IOException last = null;
            for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
                try { sink.write(key, state); return; }
                catch (IOException exception) {
                    last = exception;
                    logger.log(Level.WARNING, "Could not save a campus journal (attempt " + attempt + ").", exception);
                    if (attempt < ATTEMPTS && !pause(100L * attempt)) break;
                }
            }
            failure.accept(key, last);
        } finally { gate.unlock(); }
    }

    private static boolean pause(long millis) {
        try { Thread.sleep(millis); return true; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
    }

    @Override
    public void close() {
        synchronized (monitor) { closed = true; }
        executor.shutdown();
        try { executor.awaitTermination(30, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        Map<K, S> rest;
        synchronized (monitor) { rest = new LinkedHashMap<>(pending); pending.clear(); }
        rest.forEach(this::write);
    }
}
