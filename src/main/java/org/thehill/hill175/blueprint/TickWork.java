package org.thehill.hill175.blueprint;

import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs long blueprint jobs in small slices on the server thread. All jobs share one time budget per tick, and
 * the job that goes first rotates, so a huge job can never freeze the server or starve a small one.
 * Futures complete on the server thread.
 */
final class TickWork implements AutoCloseable {
    /** One resumable job. {@link #advance} does some work and returns true when the job is finished. */
    interface Task<T> {
        boolean advance(Budget budget) throws Exception;
        T result();
        default void cancel() { }
    }

    private record Running(Task<?> task, CompletableFuture<Object> future) { }

    private final List<Running> running = new ArrayList<>();
    private final long nanosPerTick;
    private final Logger logger;
    private final BukkitTask timer;
    private int rotation;
    private boolean closed;

    TickWork(JavaPlugin plugin, long nanosPerTick) {
        this.nanosPerTick = nanosPerTick;
        this.logger = plugin.getLogger();
        this.timer = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** Manual ticking, for tests. */
    TickWork(long nanosPerTick) {
        this.nanosPerTick = nanosPerTick;
        this.logger = Logger.getLogger(TickWork.class.getName());
        this.timer = null;
    }

    @SuppressWarnings("unchecked")
    <T> CompletableFuture<T> submit(Task<T> task) {
        CompletableFuture<Object> future = new CompletableFuture<>();
        if (closed) {
            future.completeExceptionally(new IllegalStateException("The server is stopping."));
            return (CompletableFuture<T>) (CompletableFuture<?>) future;
        }
        running.add(new Running(task, future));
        return (CompletableFuture<T>) (CompletableFuture<?>) future;
    }

    int pending() { return running.size(); }

    /** Gives every running job a turn until this tick's budget is spent. */
    void tick() {
        if (running.isEmpty()) return;
        Budget budget = Budget.nanos(nanosPerTick);
        List<Running> order = new ArrayList<>(running);
        int start = Math.floorMod(rotation++, order.size());
        for (int offset = 0; offset < order.size(); offset++) {
            Running job = order.get((start + offset) % order.size());
            if (job.future.isDone()) { finish(job, null); continue; }
            Throwable failure = null;
            boolean done = false;
            try { done = job.task.advance(budget); }
            catch (Throwable error) { failure = error; }
            if (failure != null) finish(job, failure);
            else if (done) complete(job);
            if (budget.exhausted()) break;
        }
    }

    @SuppressWarnings("unchecked")
    private void complete(Running job) {
        running.remove(job);
        try { job.future.complete(((Task<Object>) job.task).result()); }
        catch (Throwable error) { job.future.completeExceptionally(error); }
    }

    private void finish(Running job, Throwable failure) {
        running.remove(job);
        try { job.task.cancel(); }
        catch (RuntimeException error) { logger.log(Level.WARNING, "A blueprint job could not clean up.", error); }
        if (failure != null) job.future.completeExceptionally(failure);
    }

    @Override
    public void close() {
        closed = true;
        if (timer != null) timer.cancel();
        for (Running job : new ArrayList<>(running)) {
            finish(job, new IllegalStateException("The server is stopping."));
        }
    }
}
