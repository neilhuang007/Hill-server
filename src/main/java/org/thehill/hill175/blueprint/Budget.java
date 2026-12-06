package org.thehill.hill175.blueprint;

/**
 * How much work one slice of a long job may still do on the server thread. Workers consult
 * {@link #exhausted()} once after finishing each unit of work and stop when it returns true, so every slice
 * does at least one unit and the job always makes progress.
 */
@FunctionalInterface
interface Budget {
    /** Server time one tick may spend on blueprint work in total. */
    long TICK_NANOS = 5_000_000L;

    Budget UNLIMITED = () -> false;

    boolean exhausted();

    static Budget until(long deadlineNanos) { return () -> System.nanoTime() - deadlineNanos >= 0; }

    static Budget nanos(long nanos) { return until(System.nanoTime() + nanos); }

    /** Allows exactly {@code units} consultations before reporting exhaustion; used by tests and fixed-size slices. */
    static Budget units(int units) {
        int[] left = {units};
        return () -> --left[0] <= 0;
    }
}
