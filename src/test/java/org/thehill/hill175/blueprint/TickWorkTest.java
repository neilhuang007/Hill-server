package org.thehill.hill175.blueprint;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TickWorkTest {
    /** A job that needs a fixed number of slices, one unit per slice. */
    private static class Counting implements TickWork.Task<String> {
        final int needed;
        final AtomicInteger slices = new AtomicInteger();
        final AtomicInteger cancelled = new AtomicInteger();

        Counting(int needed) { this.needed = needed; }

        @Override public boolean advance(Budget budget) { return slices.incrementAndGet() >= needed; }
        @Override public String result() { return "done after " + slices.get(); }
        @Override public void cancel() { cancelled.incrementAndGet(); }
    }

    @Test
    void aJobFinishesAcrossSeveralTicksAndItsFutureCompletes() {
        try (TickWork work = new TickWork(Budget.TICK_NANOS)) {
            Counting job = new Counting(3);
            var future = work.submit(job);

            work.tick();
            work.tick();
            assertFalse(future.isDone());
            work.tick();

            assertEquals("done after 3", future.join());
            assertEquals(0, work.pending());
        }
    }

    @Test
    void aFailingJobFailsItsFutureAndIsCancelledToReleaseItsChunks() {
        try (TickWork work = new TickWork(Budget.TICK_NANOS)) {
            Counting job = new Counting(1) {
                @Override public boolean advance(Budget budget) { throw new IllegalStateException("broken"); }
            };
            var future = work.submit(job);

            work.tick();

            CompletionException error = assertThrows(CompletionException.class, future::join);
            assertEquals("broken", error.getCause().getMessage());
            assertEquals(1, job.cancelled.get());
            assertEquals(0, work.pending());
        }
    }

    @Test
    void oneHungryJobCannotStarveAnother() {
        try (TickWork work = new TickWork(1L)) {
            Counting hungry = new Counting(Integer.MAX_VALUE);
            Counting small = new Counting(1);
            work.submit(hungry);
            var finished = work.submit(small);

            // A budget of one nanosecond is spent after the first job of each tick; the first job rotates.
            for (int tick = 0; tick < 4 && !finished.isDone(); tick++) work.tick();

            assertTrue(finished.isDone(), "The small job gets a turn within a few ticks.");
            assertTrue(hungry.slices.get() >= 1);
        }
    }

    @Test
    void closingFailsRunningJobsAndRefusesNewOnes() {
        TickWork work = new TickWork(Budget.TICK_NANOS);
        Counting job = new Counting(10);
        var running = work.submit(job);

        work.close();

        assertThrows(CompletionException.class, running::join);
        assertEquals(1, job.cancelled.get());
        assertThrows(CompletionException.class, () -> work.submit(new Counting(1)).join());
    }
}
