package org.thehill.hill175.competition;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Holds submitted work until a test chooses to run it, so off-thread steps can be observed one at a time. */
final class ManualExecutor extends AbstractExecutorService {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final int capacity;
    private boolean shutdown;

    ManualExecutor() {
        this(Integer.MAX_VALUE);
    }

    ManualExecutor(int capacity) {
        this.capacity = capacity;
    }

    int queued() { return tasks.size(); }

    void runNext() { tasks.remove().run(); }

    @Override public void shutdown() { shutdown = true; }
    @Override public List<Runnable> shutdownNow() { shutdown = true; return List.copyOf(tasks); }
    @Override public boolean isShutdown() { return shutdown; }
    @Override public boolean isTerminated() { return shutdown && tasks.isEmpty(); }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }

    @Override
    public void execute(Runnable command) {
        if (shutdown || tasks.size() >= capacity) throw new RejectedExecutionException();
        tasks.add(command);
    }
}
