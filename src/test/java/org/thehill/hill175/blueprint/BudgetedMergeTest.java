package org.thehill.hill175.blueprint;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.thehill.hill175.blueprint.TestBlocks.block;

class BudgetedMergeTest {
    private static final BlockSnapshot GRASS = block("minecraft:grass_block[snowy=false]");
    private static final BlockSnapshot STONE = block("minecraft:stone");
    private static final BlockSnapshot BRICK = block("minecraft:bricks");
    private static final BlockSnapshot GLASS = block("minecraft:glass");
    private static final BudgetedMerge.ChunkLoader INSTANT = (chunkX, chunkZ) -> CompletableFuture.completedFuture(null);

    /** Changes spread over many chunks, with a campus that has each of the four possible states. */
    private static List<BlockChange> spreadChanges(TestBlocks campus) {
        List<BlockChange> changes = new ArrayList<>();
        for (int index = 0; index < 60; index++) {
            BlockPosition position = new BlockPosition((index * 37) % 400 - 100, 64 + index % 5, (index * 53) % 300 - 50);
            changes.add(new BlockChange(position, GRASS, STONE));
            switch (index % 4) {
                case 0 -> campus.with(position, GRASS);
                case 1 -> campus.with(position, STONE);
                case 2 -> campus.with(position, BRICK);
                default -> campus.with(position, GRASS);
            }
        }
        return changes;
    }

    private static void finish(BudgetedMerge.OrderedScan scan, Budget budget) throws IOException {
        int guard = 0;
        while (!scan.advance(budget)) assertTrue(++guard < 10_000, "The scan must make progress.");
    }

    @Test
    void campusUpdateScanGivesTheSameAnswerAsTheDirectMerge() throws Exception {
        TestBlocks campus = new TestBlocks();
        List<BlockChange> changes = spreadChanges(campus);
        var direct = BlueprintMerge.update(changes, campus, false, position -> true);

        var scan = new BudgetedMerge.UpdateScan(changes, campus, false, INSTANT);
        finish(scan, Budget.UNLIMITED);

        assertEquals(direct, scan.update());
        assertFalse(direct.writes().isEmpty());
        assertFalse(direct.conflicts().isEmpty());
        List<BlockPosition> expectedUnmatched = direct.conflicts().stream().map(BlockChange::position).toList();
        assertEquals(expectedUnmatched.size(), scan.unmatched().size());
        assertTrue(scan.unmatched().containsAll(expectedUnmatched));
    }

    @Test
    void ownApprovedUpdateNeverOverwritesLaterEditsButIsRememberedAsDifferent() throws Exception {
        TestBlocks campus = new TestBlocks();
        List<BlockChange> changes = spreadChanges(campus);

        var scan = new BudgetedMerge.UpdateScan(changes, campus, true, INSTANT);
        finish(scan, Budget.UNLIMITED);

        assertTrue(scan.update().writes().isEmpty());
        assertTrue(scan.update().conflicts().isEmpty());
        assertFalse(scan.unmatched().isEmpty(), "Blocks that still differ must stay in the changed-area journal.");
    }

    @Test
    void aSmallBudgetSpreadsTheScanOverManySlicesWithTheSameResult() throws Exception {
        TestBlocks campus = new TestBlocks();
        List<BlockChange> changes = spreadChanges(campus);
        var whole = new BudgetedMerge.UpdateScan(changes, campus, false, INSTANT);
        finish(whole, Budget.UNLIMITED);

        var sliced = new BudgetedMerge.UpdateScan(changes, campus, false, INSTANT);
        int slices = 0;
        while (!sliced.advance(Budget.units(3))) slices++;

        assertTrue(slices >= changes.size() / 3 - 1, "Each slice visits only a few blocks.");
        assertEquals(whole.update(), sliced.update());
    }

    @Test
    void scanWaitsForChunksAndNeverRequestsMoreThanTheWindow() throws Exception {
        TestBlocks campus = new TestBlocks();
        List<BlockChange> changes = new ArrayList<>();
        for (int chunk = 0; chunk < 20; chunk++) {
            BlockPosition position = new BlockPosition(chunk * 16, 64, 0);
            changes.add(new BlockChange(position, GRASS, STONE));
            campus.with(position, GRASS);
        }
        Map<Integer, CompletableFuture<Object>> loads = new LinkedHashMap<>();
        BudgetedMerge.ChunkLoader slow = (chunkX, chunkZ) -> loads.computeIfAbsent(chunkX, key -> new CompletableFuture<>());
        var scan = new BudgetedMerge.UpdateScan(changes, campus, false, slow);

        assertFalse(scan.advance(Budget.UNLIMITED));
        assertEquals(BudgetedMerge.LOAD_WINDOW, loads.size());
        assertEquals(0, scan.visited());

        loads.get(0).complete(null);
        assertFalse(scan.advance(Budget.UNLIMITED), "The next chunk is still loading.");
        assertEquals(1, scan.visited());

        loads.values().forEach(load -> load.complete(null));
        int guard = 0;
        while (!scan.advance(Budget.UNLIMITED)) {
            final int round = ++guard;
            assertTrue(round < 100);
            loads.values().forEach(load -> load.complete(null));
        }
        assertEquals(20, scan.update().writes().size());
    }

    @Test
    void aChunkThatCannotBeLoadedFailsTheScan() {
        TestBlocks campus = new TestBlocks();
        List<BlockChange> changes = List.of(new BlockChange(new BlockPosition(0, 64, 0), GRASS, STONE));
        BudgetedMerge.ChunkLoader failing = (chunkX, chunkZ) -> CompletableFuture.failedFuture(new IllegalStateException("gone"));
        var scan = new BudgetedMerge.UpdateScan(changes, campus, false, failing);

        assertThrows(IOException.class, () -> scan.advance(Budget.UNLIMITED));
    }

    @Test
    void approvalPlanScanGivesTheSameAnswerAsTheDirectPlan() throws Exception {
        TestBlocks blueprint = new TestBlocks();
        List<BlockChange> request = spreadChanges(blueprint);
        var direct = BlueprintMerge.plan(request, blueprint);

        var scan = new BudgetedMerge.PlanScan(request, blueprint, INSTANT);
        finish(scan, Budget.units(7));

        assertEquals(direct, scan.plan());
    }

    @Test
    void rollbackScanGivesTheSameAnswerAsTheDirectRevert() throws Exception {
        BlockPosition twice = new BlockPosition(0, 64, 0);
        BlockPosition once = new BlockPosition(300, 64, 40);
        TestBlocks live = new TestBlocks().with(twice, GLASS).with(once, BRICK);
        List<List<BlockChange>> later = List.of(List.of(new BlockChange(twice, GRASS, STONE)),
                List.of(new BlockChange(twice, STONE, GLASS), new BlockChange(once, STONE, BRICK)));
        var direct = BlueprintMerge.revert(later, live);

        var scan = BudgetedMerge.RevertScan.of(BlueprintMerge.wanted(later), live, INSTANT);
        finish(scan, Budget.UNLIMITED);

        assertEquals(direct.size(), scan.changes().size());
        assertTrue(scan.changes().containsAll(direct));
    }

    @Test
    void writerRunsThreePassesAndEndsWithEveryBlockVerified() throws Exception {
        TestBlocks target = new TestBlocks();
        BlockSnapshot chest = TestBlocks.chest("minecraft:chest[facing=north]");
        List<BlockChange> writes = new ArrayList<>();
        for (int index = 0; index < 10; index++) writes.add(new BlockChange(new BlockPosition(index, 64, 0), GRASS, index == 4 ? chest : STONE));
        var writer = new BudgetedMerge.Writer(writes, target);

        int slices = 0;
        while (!writer.advance(Budget.units(2))) slices++;

        assertTrue(slices > 5, "The writes are spread over several slices.");
        assertEquals(10, writer.total());
        assertEquals(chest, target.read(new BlockPosition(4, 64, 0)));
        List<String> expected = new ArrayList<>(java.util.Collections.nCopies(10, "shape"));
        expected.add("entity");
        expected.addAll(java.util.Collections.nCopies(10, "verify"));
        assertEquals(expected, target.calls);
    }

    @Test
    void writerFailsWhenABlockDoesNotMatchAfterwards() {
        TestBlocks target = new TestBlocks();
        BlockPosition stuck = new BlockPosition(1, 64, 0);
        target.ignoringWrites.add(stuck);
        Map<BlockPosition, BlockSnapshot> blocks = new HashMap<>();
        blocks.put(new BlockPosition(0, 64, 0), STONE);
        blocks.put(stuck, STONE);
        var writer = new BudgetedMerge.Writer(blocks, target);

        assertThrows(IOException.class, () -> writer.advance(Budget.UNLIMITED));
    }
}
