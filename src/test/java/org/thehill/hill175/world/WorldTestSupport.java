package org.thehill.hill175.world;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;

/** Deterministic stand-ins for the server thread and the world IO thread. */
final class WorldTestSupport {
    private WorldTestSupport() {
    }

    /** Runs everything immediately on the calling thread. */
    static MainThread inlineMainThread() {
        return new MainThread() {
            @Override
            public void execute(Runnable task) {
                task.run();
            }

            @Override
            public void executeLater(Runnable task, long ticks) {
                task.run();
            }
        };
    }

    /** Holds tasks until the test runs them, like a slow IO thread. */
    static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> queued = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            queued.add(task);
        }

        int pending() {
            return queued.size();
        }

        boolean runNext() {
            Runnable next = queued.poll();
            if (next == null) {
                return false;
            }
            next.run();
            return true;
        }

        void runAll() {
            while (runNext()) {
                // keep draining
            }
        }
    }

    /** Main thread stand-in that queues work so a test can decide when the "next tick" happens. */
    static final class ManualMainThread implements MainThread {
        private final ArrayDeque<Runnable> queued = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            queued.add(task);
        }

        @Override
        public void executeLater(Runnable task, long ticks) {
            queued.add(task);
        }

        int pending() {
            return queued.size();
        }

        /** Runs only what is queued now; work queued meanwhile waits for the next tick. */
        void runTick() {
            int count = queued.size();
            for (int index = 0; index < count; index++) {
                queued.poll().run();
            }
        }

        void runAll() {
            Runnable next;
            while ((next = queued.poll()) != null) {
                next.run();
            }
        }
    }
}
