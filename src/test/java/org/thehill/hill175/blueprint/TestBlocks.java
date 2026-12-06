package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** An in-memory world for tests. It records which pass wrote each block, and can ignore writes to chosen blocks. */
final class TestBlocks implements BlueprintMerge.Blocks {
    static final BlockSnapshot AIR = block("minecraft:air");

    final Map<BlockPosition, BlockSnapshot> blocks = new HashMap<>();
    final List<String> calls = new ArrayList<>();
    final Set<BlockPosition> ignoringWrites = new HashSet<>();

    static BlockSnapshot block(String data) { return new BlockSnapshot(data, null); }

    static BlockSnapshot chest(String data) { return new BlockSnapshot(data, new byte[]{1, 2, 3}); }

    TestBlocks with(BlockPosition position, BlockSnapshot snapshot) {
        blocks.put(position, snapshot);
        return this;
    }

    @Override public BlockSnapshot read(BlockPosition position) { return blocks.getOrDefault(position, AIR); }

    @Override
    public void write(BlockPosition position, BlockSnapshot snapshot) {
        calls.add("shape");
        if (!ignoringWrites.contains(position)) blocks.put(position, snapshot);
    }

    @Override
    public void writeEntity(BlockPosition position, BlockSnapshot snapshot) throws IOException {
        calls.add("entity");
    }

    @Override
    public void verify(BlockPosition position, BlockSnapshot snapshot) throws IOException {
        calls.add("verify");
        BlueprintMerge.Blocks.super.verify(position, snapshot);
    }
}
