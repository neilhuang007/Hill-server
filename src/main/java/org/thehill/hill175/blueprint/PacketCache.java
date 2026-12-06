package org.thehill.hill175.blueprint;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Recently used blueprint update packets. A packet is read, checksummed and decoded on a worker thread, never on the
 * server thread, and two callers asking for the same packet share one read.
 */
final class PacketCache {
    private final Executor workers;
    private final int capacity;
    private final Map<Long, CompletableFuture<List<BlockChange>>> entries = new LinkedHashMap<>(16, 0.75f, true);

    PacketCache(Executor workers, int capacity) {
        this.workers = workers;
        this.capacity = Math.max(1, capacity);
    }

    /** The packet of update {@code number}; {@code loader} runs on a worker only when it is neither cached nor loading. */
    CompletableFuture<List<BlockChange>> get(long number, Callable<List<BlockChange>> loader) {
        CompletableFuture<List<BlockChange>> future = new CompletableFuture<>();
        synchronized (this) {
            CompletableFuture<List<BlockChange>> existing = entries.get(number);
            if (existing != null && !existing.isCompletedExceptionally()) return existing;
            entries.put(number, future);
            trim();
        }
        try { workers.execute(() -> load(number, future, loader)); }
        catch (RejectedExecutionException exception) { fail(number, future, exception); }
        return future;
    }

    /** The packet if it is already loaded. */
    synchronized List<BlockChange> cached(long number) {
        CompletableFuture<List<BlockChange>> existing = entries.get(number);
        return existing != null && existing.isDone() && !existing.isCompletedExceptionally() ? existing.join() : null;
    }

    synchronized int size() { return entries.size(); }

    synchronized void clear() { entries.clear(); }

    private void load(long number, CompletableFuture<List<BlockChange>> future, Callable<List<BlockChange>> loader) {
        try { future.complete(loader.call()); }
        catch (Exception exception) { fail(number, future, exception); }
    }

    private void fail(long number, CompletableFuture<List<BlockChange>> future, Exception exception) {
        synchronized (this) { entries.remove(number, future); }
        future.completeExceptionally(exception);
    }

    /** Drops the least recently used finished packets; packets that are still loading stay. */
    private void trim() {
        Iterator<Map.Entry<Long, CompletableFuture<List<BlockChange>>>> iterator = entries.entrySet().iterator();
        while (entries.size() > capacity && iterator.hasNext()) {
            if (iterator.next().getValue().isDone()) iterator.remove();
        }
    }
}
