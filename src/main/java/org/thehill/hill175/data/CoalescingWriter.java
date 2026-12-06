package org.thehill.hill175.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Hands disk writes to one background thread so the Paper main thread never waits for IO.
 *
 * <p>Submissions are coalesced per key (only the newest value for a key is written), keys are
 * written in the order they first became dirty, and a write is held back for a short coalescing
 * window so bursts collapse into a single write. The worker thread exists only while there is
 * pending work. A failed write is logged and retried after a delay, or sooner when a newer value
 * for the same key is submitted. After {@link #close(long)} the writer stays usable and writes
 * synchronously on the calling thread, so late submissions during shutdown are not lost.
 */
final class CoalescingWriter<K, V> {
    @FunctionalInterface
    interface Sink<K, V> {
        void write(K key, V value) throws IOException;
    }

    private enum Outcome { WRITTEN, RETRY, DROPPED }

    private record Job<K, V>(K key, V value, long dueAtNanos) {
    }

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long FAILURE_LOG_INTERVAL = 30;

    private final String threadName;
    private final Logger logger;
    private final Sink<K, V> sink;
    private final long coalesceNanos;
    private final long retryNanos;
    private final Object monitor = new Object();
    private final Object sinkLock = new Object();
    private final LinkedHashMap<K, Job<K, V>> pending = new LinkedHashMap<>();
    private Thread worker;
    private K inFlightKey;
    private boolean busy;
    private boolean closed;
    private int flushWaiters;
    private long failures;
    private long consecutiveFailures;
    private long completedWrites;

    CoalescingWriter(String threadName, Logger logger, Sink<K, V> sink, long coalesceMillis, long retryMillis) {
        this.threadName = Objects.requireNonNull(threadName, "threadName");
        this.logger = logger == null ? Logger.getAnonymousLogger() : logger;
        this.sink = Objects.requireNonNull(sink, "sink");
        this.coalesceNanos = Math.max(0L, coalesceMillis) * NANOS_PER_MILLI;
        this.retryNanos = Math.max(1L, retryMillis) * NANOS_PER_MILLI;
    }

    /** Queues a value for the key without blocking on IO. A newer value replaces an unwritten older one. */
    void submit(K key, V value) {
        Objects.requireNonNull(key, "key");
        synchronized (monitor) {
            if (!closed) {
                enqueue(key, value);
                return;
            }
        }
        writeSynchronously(key, value);
    }

    /** Blocks until everything submitted so far is written, a write fails, or the timeout passes. */
    boolean flush(long timeoutMillis) {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * NANOS_PER_MILLI;
        synchronized (monitor) {
            if (isIdle()) {
                return true;
            }
            long failuresAtStart = failures;
            flushWaiters++;
            startWorkerIfNeeded();
            monitor.notifyAll();
            try {
                return awaitIdle(deadline, failuresAtStart);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                flushWaiters--;
            }
        }
    }

    /** Flushes, stops the worker and switches to synchronous writes. Returns true when nothing was left unwritten. */
    boolean close(long timeoutMillis) {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * NANOS_PER_MILLI;
        boolean flushed = flush(timeoutMillis);
        Thread workerToJoin;
        int dropped;
        synchronized (monitor) {
            closed = true;
            workerToJoin = worker;
            dropped = pending.size();
            monitor.notifyAll();
        }
        joinWorker(workerToJoin, deadline);
        if (dropped > 0) {
            logger.severe(threadName + " closed with " + dropped + " write(s) still pending.");
        }
        return flushed && dropped == 0;
    }

    boolean hasUnwritten(K key) {
        synchronized (monitor) {
            return pending.containsKey(key) || (busy && Objects.equals(inFlightKey, key));
        }
    }

    long completedWrites() {
        synchronized (monitor) {
            return completedWrites;
        }
    }

    private void enqueue(K key, V value) {
        long now = System.nanoTime();
        Job<K, V> existing = pending.get(key);
        long dueAt = existing == null ? now + coalesceNanos : Math.min(existing.dueAtNanos(), now + coalesceNanos);
        pending.put(key, new Job<>(key, value, dueAt));
        startWorkerIfNeeded();
        monitor.notifyAll();
    }

    private boolean isIdle() {
        return pending.isEmpty() && !busy;
    }

    private boolean awaitIdle(long deadline, long failuresAtStart) throws InterruptedException {
        while (!isIdle()) {
            long remaining = deadline - System.nanoTime();
            if (failures != failuresAtStart || remaining <= 0) {
                return false;
            }
            waitNanos(remaining);
        }
        return failures == failuresAtStart;
    }

    private void waitNanos(long nanos) throws InterruptedException {
        monitor.wait(nanos / NANOS_PER_MILLI, (int) (nanos % NANOS_PER_MILLI));
    }

    private void startWorkerIfNeeded() {
        if (worker != null || pending.isEmpty()) {
            return;
        }
        Thread thread = new Thread(this::runWorker, threadName);
        thread.setDaemon(true);
        worker = thread;
        thread.start();
    }

    private void runWorker() {
        try {
            Job<K, V> job = takeNextJob();
            while (job != null) {
                Outcome outcome = write(job);
                finishJob(job, outcome);
                job = takeNextJob();
            }
        } finally {
            releaseWorker();
        }
    }

    private void releaseWorker() {
        synchronized (monitor) {
            if (worker == Thread.currentThread()) {
                worker = null;
                busy = false;
                inFlightKey = null;
            }
            monitor.notifyAll();
        }
    }

    private Job<K, V> takeNextJob() {
        synchronized (monitor) {
            while (true) {
                if (pending.isEmpty()) {
                    worker = null;
                    monitor.notifyAll();
                    return null;
                }
                Job<K, V> job = firstDueJob(System.nanoTime());
                if (job != null) {
                    pending.remove(job.key());
                    busy = true;
                    inFlightKey = job.key();
                    return job;
                }
                awaitDueJob();
            }
        }
    }

    private Job<K, V> firstDueJob(long now) {
        boolean isUrgent = closed || flushWaiters > 0;
        for (Map.Entry<K, Job<K, V>> candidate : pending.entrySet()) {
            if (isUrgent || candidate.getValue().dueAtNanos() - now <= 0) {
                return candidate.getValue();
            }
        }
        return null;
    }

    private void awaitDueJob() {
        long now = System.nanoTime();
        long soonest = Long.MAX_VALUE;
        for (Job<K, V> candidate : pending.values()) {
            soonest = Math.min(soonest, candidate.dueAtNanos() - now);
        }
        try {
            waitNanos(Math.max(soonest, 1L));
        } catch (InterruptedException exception) {
            closed = true;
            Thread.currentThread().interrupt();
        }
    }

    private Outcome write(Job<K, V> job) {
        synchronized (sinkLock) {
            return attempt(job.key(), job.value());
        }
    }

    private Outcome attempt(K key, V value) {
        try {
            sink.write(key, value);
            return Outcome.WRITTEN;
        } catch (IOException | UncheckedIOException exception) {
            logFailure("Could not persist " + key + "; will retry", exception);
            return Outcome.RETRY;
        } catch (RuntimeException exception) {
            logFailure("Could not serialize " + key + "; dropping this write", exception);
            return Outcome.DROPPED;
        }
    }

    private void logFailure(String message, Exception exception) {
        boolean shouldLog;
        synchronized (monitor) {
            consecutiveFailures++;
            shouldLog = consecutiveFailures == 1 || consecutiveFailures % FAILURE_LOG_INTERVAL == 0;
        }
        if (shouldLog) {
            logger.log(Level.SEVERE, message, exception);
        }
    }

    private void finishJob(Job<K, V> job, Outcome outcome) {
        synchronized (monitor) {
            busy = false;
            inFlightKey = null;
            if (outcome == Outcome.WRITTEN) {
                completedWrites++;
                consecutiveFailures = 0;
            } else {
                failures++;
                scheduleRetry(job, outcome);
            }
            monitor.notifyAll();
        }
    }

    private void scheduleRetry(Job<K, V> job, Outcome outcome) {
        if (outcome != Outcome.RETRY || closed || pending.containsKey(job.key())) {
            return;
        }
        pending.put(job.key(), new Job<>(job.key(), job.value(), System.nanoTime() + retryNanos));
    }

    private void writeSynchronously(K key, V value) {
        synchronized (sinkLock) {
            Outcome outcome = attempt(key, value);
            if (outcome == Outcome.WRITTEN) {
                synchronized (monitor) {
                    completedWrites++;
                    consecutiveFailures = 0;
                }
            }
        }
    }

    private void joinWorker(Thread workerToJoin, long deadline) {
        if (workerToJoin == null || workerToJoin == Thread.currentThread()) {
            return;
        }
        long remainingMillis = Math.max(1L, (deadline - System.nanoTime()) / NANOS_PER_MILLI);
        try {
            workerToJoin.join(remainingMillis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }
}
