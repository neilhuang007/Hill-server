package org.thehill.hill175.world;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * One background thread for world-folder IO (template copies and world deletions). Jobs run in
 * submission order, one at a time, so two jobs can never touch the same folder concurrently.
 */
final class WorldIo {
    @FunctionalInterface
    interface Task<T> {
        T run() throws Exception;
    }

    private final Executor executor;
    private volatile boolean shuttingDown;

    WorldIo(String threadName) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), job -> {
            Thread thread = new Thread(job, threadName);
            thread.setDaemon(true);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
    }

    /** For tests: runs each job on the supplied executor. */
    WorldIo(Executor executor) {
        this.executor = executor;
    }

    boolean isShuttingDown() {
        return shuttingDown;
    }

    /** Queues the task. The returned future completes on the IO thread; callers hop to the server thread. */
    <T> CompletableFuture<T> submit(Task<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (shuttingDown) {
            result.completeExceptionally(new IllegalStateException("The server is shutting down."));
            return result;
        }
        try {
            executor.execute(() -> {
                try {
                    result.complete(task.run());
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException exception) {
            result.completeExceptionally(new IllegalStateException("The server is shutting down.", exception));
        }
        return result;
    }

    /**
     * Stops accepting jobs and waits briefly for the queue to drain. Jobs that observe
     * {@link #isShuttingDown()} (template copies) abandon their work at once.
     */
    void shutdown(long waitMillis, Logger logger) {
        shuttingDown = true;
        if (!(executor instanceof ExecutorService service)) {
            return;
        }
        service.shutdown();
        try {
            if (service.awaitTermination(Math.max(0L, waitMillis), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        int abandoned = service.shutdownNow().size();
        logger.warning("World folder jobs were still running at shutdown; " + abandoned
                + " queued job(s) were abandoned. Leftover temporary copies are removed on the next start.");
    }
}
