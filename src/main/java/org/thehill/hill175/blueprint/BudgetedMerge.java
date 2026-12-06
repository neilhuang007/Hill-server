package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntToLongFunction;

/**
 * Resumable forms of the block-level merge rules in {@link BlueprintMerge}. Reads and writes happen a few at a time
 * within a {@link Budget}, chunks are loaded without blocking just ahead of the reads, and the results are exactly
 * what the one-shot versions return. The caller owns the chunk loader and releases its chunks when finished.
 */
final class BudgetedMerge {
    /** How many chunks are requested ahead of the one being read. */
    static final int LOAD_WINDOW = 8;

    private BudgetedMerge() { }

    @FunctionalInterface
    interface ChunkLoader {
        CompletableFuture<?> load(int chunkX, int chunkZ);
    }

    static long chunkOf(BlockPosition position) { return ChunkTickets.key(position.blockX() >> 4, position.blockZ() >> 4); }

    /** Visits items grouped by chunk, so each chunk is loaded once and read while it is loaded. */
    abstract static class OrderedScan {
        private final int size;
        private final int[] order;
        private final long[] chunkAt;
        private final long[] distinct;
        private final ChunkLoader loader;
        private final Map<Long, CompletableFuture<?>> loads = new HashMap<>();
        private int cursor;
        private int startedKeys;
        private int currentKey;

        OrderedScan(int size, IntToLongFunction chunkOfItem, ChunkLoader loader) {
            this.size = size;
            this.loader = loader;
            long[] itemChunk = new long[size];
            Integer[] indexes = new Integer[size];
            for (int index = 0; index < size; index++) {
                itemChunk[index] = chunkOfItem.applyAsLong(index);
                indexes[index] = index;
            }
            Arrays.sort(indexes, Comparator.comparingLong((Integer index) -> itemChunk[index]));
            order = new int[size];
            chunkAt = new long[size];
            long[] unique = new long[size];
            int uniqueCount = 0;
            for (int position = 0; position < size; position++) {
                order[position] = indexes[position];
                chunkAt[position] = itemChunk[indexes[position]];
                if (position == 0 || chunkAt[position] != chunkAt[position - 1]) unique[uniqueCount++] = chunkAt[position];
            }
            distinct = Arrays.copyOf(unique, uniqueCount);
        }

        /** Reads or classifies one item; its chunk is loaded. */
        protected abstract void visit(int index) throws IOException;

        final int visited() { return cursor; }
        final int total() { return size; }

        /** Returns true when every item was visited. Returns false while waiting for chunks or out of budget. */
        final boolean advance(Budget budget) throws IOException {
            startLoads();
            while (cursor < size) {
                long key = chunkAt[cursor];
                CompletableFuture<?> load = loads.get(key);
                if (load == null || !load.isDone()) return false;
                if (load.isCompletedExceptionally()) throw new IOException("Part of the area could not be loaded.");
                visit(order[cursor]);
                cursor++;
                if (cursor < size && chunkAt[cursor] != key) { currentKey++; startLoads(); }
                if (cursor < size && budget.exhausted()) return false;
            }
            return true;
        }

        private void startLoads() {
            while (startedKeys < distinct.length && startedKeys - currentKey < LOAD_WINDOW) {
                long key = distinct[startedKeys++];
                loads.put(key, loader.load(ChunkTickets.chunkX(key), ChunkTickets.chunkZ(key)));
            }
        }
    }

    /** Brings one approved update into a campus: the incremental form of {@link BlueprintMerge#update}. */
    static final class UpdateScan extends OrderedScan {
        private static final byte MATCHED = 1;
        private static final byte OWN_DIFFERS = 2;
        private static final byte WRITE = 3;
        private static final byte CONFLICT = 4;
        private final List<BlockChange> changes;
        private final BlueprintMerge.Blocks campus;
        private final boolean ownRevision;
        private final byte[] outcome;
        private final BlockSnapshot[] mine;

        /** {@code changes} must already be limited to blocks the campus owner may change. */
        UpdateScan(List<BlockChange> changes, BlueprintMerge.Blocks campus, boolean ownRevision, ChunkLoader loader) {
            super(changes.size(), index -> chunkOf(changes.get(index).position()), loader);
            this.changes = changes;
            this.campus = campus;
            this.ownRevision = ownRevision;
            outcome = new byte[changes.size()];
            mine = new BlockSnapshot[changes.size()];
        }

        @Override
        protected void visit(int index) throws IOException {
            BlockChange change = changes.get(index);
            BlockSnapshot current = campus.read(change.position());
            if (current.equals(change.after())) outcome[index] = MATCHED;
            else if (ownRevision) outcome[index] = OWN_DIFFERS;
            else if (current.equals(change.before())) { outcome[index] = WRITE; mine[index] = current; }
            else outcome[index] = CONFLICT;
        }

        BlueprintMerge.Update update() {
            List<BlockChange> writes = new ArrayList<>();
            List<BlockChange> conflicts = new ArrayList<>();
            for (int index = 0; index < changes.size(); index++) {
                BlockChange change = changes.get(index);
                if (outcome[index] == WRITE) writes.add(new BlockChange(change.position(), mine[index], change.after()));
                else if (outcome[index] == CONFLICT) conflicts.add(change);
            }
            return new BlueprintMerge.Update(writes, conflicts);
        }

        /** Blocks of the update that the campus still shows differently: the changed-area journal must cover them. */
        List<BlockPosition> unmatched() {
            List<BlockPosition> positions = new ArrayList<>();
            for (int index = 0; index < changes.size(); index++) {
                if (outcome[index] == OWN_DIFFERS || outcome[index] == CONFLICT) positions.add(changes.get(index).position());
            }
            return positions;
        }
    }

    /** Checks a proposal against the blueprint: the incremental form of {@link BlueprintMerge#plan}. */
    static final class PlanScan extends OrderedScan {
        private static final byte APPLIED = 1;
        private static final byte APPLICABLE = 2;
        private static final byte CONFLICT = 3;
        private final List<BlockChange> changes;
        private final BlueprintMerge.Blocks target;
        private final byte[] outcome;
        private final BlockSnapshot[] current;

        PlanScan(List<BlockChange> changes, BlueprintMerge.Blocks target, ChunkLoader loader) throws IOException {
            super(changes.size(), index -> chunkOf(changes.get(index).position()), loader);
            if (changes.size() > BlueprintRepository.MAXIMUM_CHANGES) throw new IOException("Proposal exceeds the safe merge limit.");
            this.changes = changes;
            this.target = target;
            outcome = new byte[changes.size()];
            current = new BlockSnapshot[changes.size()];
        }

        @Override
        protected void visit(int index) throws IOException {
            BlockChange change = changes.get(index);
            BlockSnapshot now = target.read(change.position());
            if (now.equals(change.after())) outcome[index] = APPLIED;
            else if (now.equals(change.before())) outcome[index] = APPLICABLE;
            else { outcome[index] = CONFLICT; current[index] = now; }
        }

        BlueprintMerge.Plan plan() {
            List<BlockChange> applicable = new ArrayList<>();
            List<BlueprintMerge.Conflict> conflicts = new ArrayList<>();
            int alreadyApplied = 0;
            for (int index = 0; index < changes.size(); index++) {
                if (outcome[index] == APPLIED) alreadyApplied++;
                else if (outcome[index] == APPLICABLE) applicable.add(changes.get(index));
                else conflicts.add(new BlueprintMerge.Conflict(changes.get(index), current[index]));
            }
            return new BlueprintMerge.Plan(applicable, conflicts, alreadyApplied);
        }
    }

    /** Works out what a rollback must change: the incremental form of {@link BlueprintMerge#revert}. */
    static final class RevertScan extends OrderedScan {
        private final List<Map.Entry<BlockPosition, BlockSnapshot>> wanted;
        private final BlueprintMerge.Blocks live;
        private final BlockSnapshot[] now;

        static RevertScan of(Map<BlockPosition, BlockSnapshot> wanted, BlueprintMerge.Blocks live, ChunkLoader loader) {
            return new RevertScan(new ArrayList<>(wanted.entrySet()), live, loader);
        }

        private RevertScan(List<Map.Entry<BlockPosition, BlockSnapshot>> wanted, BlueprintMerge.Blocks live, ChunkLoader loader) {
            super(wanted.size(), index -> chunkOf(wanted.get(index).getKey()), loader);
            this.wanted = wanted;
            this.live = live;
            now = new BlockSnapshot[wanted.size()];
        }

        @Override
        protected void visit(int index) throws IOException { now[index] = live.read(wanted.get(index).getKey()); }

        List<BlockChange> changes() {
            List<BlockChange> changes = new ArrayList<>();
            for (int index = 0; index < wanted.size(); index++) {
                var entry = wanted.get(index);
                if (!now[index].equals(entry.getValue())) changes.add(new BlockChange(entry.getKey(), now[index], entry.getValue()));
            }
            return changes;
        }
    }

    /** Applies block changes in the three passes of a batch write, a few blocks at a time. */
    static final class Writer {
        private static final int SHAPES = 0;
        private static final int ENTITIES = 1;
        private static final int VERIFY = 2;
        private final List<Map.Entry<BlockPosition, BlockSnapshot>> blocks;
        private final BlueprintMerge.Blocks target;
        private int pass;
        private int cursor;

        Writer(List<BlockChange> writes, BlueprintMerge.Blocks target) {
            Map<BlockPosition, BlockSnapshot> unique = new LinkedHashMap<>();
            for (BlockChange change : writes) unique.put(change.position(), change.after());
            this.blocks = new ArrayList<>(unique.entrySet());
            this.target = target;
        }

        Writer(Map<BlockPosition, BlockSnapshot> blocks, BlueprintMerge.Blocks target) {
            this.blocks = new ArrayList<>(blocks.entrySet());
            this.target = target;
        }

        int total() { return blocks.size(); }

        /** Returns true when every block is written and verified. */
        boolean advance(Budget budget) throws IOException {
            while (pass <= VERIFY) {
                if (cursor >= blocks.size()) { pass++; cursor = 0; continue; }
                var block = blocks.get(cursor++);
                if (apply(block.getKey(), block.getValue()) && budget.exhausted()) return false;
            }
            return true;
        }

        private boolean apply(BlockPosition position, BlockSnapshot snapshot) throws IOException {
            switch (pass) {
                case SHAPES -> target.writeShape(position, snapshot);
                case ENTITIES -> {
                    if (!snapshot.hasStructure()) return false;
                    target.writeEntity(position, snapshot);
                }
                default -> target.verify(position, snapshot);
            }
            return true;
        }
    }
}
