package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.util.List;
import java.util.function.Function;

/** Resumable block jobs for {@link TickWork}: read a set of blocks, then optionally write some of them. */
final class BlockJobs {
    private BlockJobs() { }

    /**
     * Runs a scan, then writes whatever the scan decided to write, a few blocks at a time. {@code cleanup} runs
     * when the job finishes or is cancelled, and releases the chunks the scan was holding.
     */
    static final class ScanAndApply<S extends BudgetedMerge.OrderedScan> implements TickWork.Task<S> {
        private final S scan;
        private final Function<S, List<BlockChange>> writesOf;
        private final BlueprintMerge.Blocks target;
        private final Runnable cleanup;
        private BudgetedMerge.Writer writer;
        private boolean cleaned;

        ScanAndApply(S scan, Function<S, List<BlockChange>> writesOf, BlueprintMerge.Blocks target, Runnable cleanup) {
            this.scan = scan;
            this.writesOf = writesOf;
            this.target = target;
            this.cleanup = cleanup;
        }

        /** A scan whose results are only read. */
        static <S extends BudgetedMerge.OrderedScan> ScanAndApply<S> readOnly(S scan, Runnable cleanup) {
            return new ScanAndApply<>(scan, ignored -> List.of(), null, cleanup);
        }

        @Override
        public boolean advance(Budget budget) throws IOException {
            if (writer == null) {
                if (!scan.advance(budget)) return false;
                writer = new BudgetedMerge.Writer(writesOf.apply(scan), target);
            }
            if (!writer.advance(budget)) return false;
            finish();
            return true;
        }

        @Override public S result() { return scan; }

        @Override public void cancel() { finish(); }

        private void finish() {
            if (cleaned) return;
            cleaned = true;
            cleanup.run();
        }
    }

    /** Writes blocks the caller already decided on. The chunks are held by the caller until {@code cleanup} runs. */
    static final class Apply implements TickWork.Task<Integer> {
        private final BudgetedMerge.Writer writer;
        private final Runnable cleanup;
        private boolean cleaned;

        Apply(BudgetedMerge.Writer writer, Runnable cleanup) {
            this.writer = writer;
            this.cleanup = cleanup;
        }

        @Override
        public boolean advance(Budget budget) throws IOException {
            if (!writer.advance(budget)) return false;
            finish();
            return true;
        }

        @Override public Integer result() { return writer.total(); }

        @Override public void cancel() { finish(); }

        private void finish() {
            if (cleaned) return;
            cleaned = true;
            cleanup.run();
        }
    }
}
