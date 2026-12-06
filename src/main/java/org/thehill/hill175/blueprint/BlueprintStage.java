package org.thehill.hill175.blueprint;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.model.BuildRegion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/**
 * Captures chunks as immutable snapshots on the server thread, a few chunks per tick, and compares two captures off
 * it. A student snapshot captures a campus and the blueprint chunk by chunk; a staff edit compares a chunk captured
 * before its first edit with the same chunk afterwards.
 */
final class BlueprintStage {
    private static final long MAXIMUM_TILE_BYTES = 16_777_216L;

    record Result(List<BlockChange> changes, Set<String> cleanChunks, long sequence) { }

    /** One chunk at one moment: its blocks plus full data of chests, signs and other block entities. */
    record Side(ChunkSnapshot snapshot, Map<Integer, BlockSnapshot> tiles) { }

    record Pair(int chunkX, int chunkZ, Side before, Side after) { }

    /** Area and height limits shared by both sides of a comparison. */
    record Bounds(List<BuildRegion> regions, int minimumY, int maximumY, int minimumHeight) {
        static Bounds of(World world, List<BuildRegion> regions) {
            int minimumY = Math.max(world.getMinHeight(), regions.stream().mapToInt(BuildRegion::minY).min().orElseThrow());
            int maximumY = Math.min(world.getMaxHeight() - 1, regions.stream().mapToInt(BuildRegion::maxY).max().orElseThrow());
            return new Bounds(List.copyOf(regions), minimumY, maximumY, world.getMinHeight());
        }
        boolean inside(int blockX, int blockY, int blockZ) {
            for (BuildRegion region : regions) if (region.contains(blockX, blockY, blockZ)) return true;
            return false;
        }
    }

    private record Captured(List<Pair> pairs, long sequence) { }

    private BlueprintStage() { }

    /** Compares a campus with the blueprint: before is the blueprint, after is the campus. */
    static CompletableFuture<Result> run(JavaPlugin plugin, TickWork work, ChunkTickets tickets, World campus, World blueprint,
                                         List<String> chunks, List<BuildRegion> regions, int limit, LongSupplier sequence) {
        CompletableFuture<Result> result = new CompletableFuture<>();
        Bounds bounds = Bounds.of(campus, regions);
        List<int[]> coordinates = chunks.stream().map(BlueprintStage::chunk).toList();
        ChunkHold campusChunks = new ChunkHold(tickets, campus);
        ChunkHold blueprintChunks = new ChunkHold(tickets, blueprint);
        List<CompletableFuture<?>> loads = new ArrayList<>();
        for (int[] chunk : coordinates) {
            loads.add(campusChunks.load(chunk[0], chunk[1]));
            loads.add(blueprintChunks.load(chunk[0], chunk[1]));
        }
        CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).whenComplete((ignored, loadError) ->
                onServerThread(plugin, () -> {
                    if (loadError != null) {
                        release(campusChunks, blueprintChunks);
                        result.completeExceptionally(new IOException("Some of your campus could not be loaded.", loadError));
                        return;
                    }
                    work.submit(new Capture(campus, blueprint, bounds, coordinates, sequence)).whenComplete((captured, error) -> {
                        release(campusChunks, blueprintChunks);
                        if (error != null) { result.completeExceptionally(unwrap(error)); return; }
                        compareLater(plugin, captured.pairs(), bounds, limit, captured.sequence()).whenComplete((compared, failure) -> {
                            if (failure != null) result.completeExceptionally(unwrap(failure));
                            else result.complete(compared);
                        });
                    });
                }));
        return result;
    }

    /**
     * Captures the current state of chunks that were captured earlier, a few per tick. The chunks must stay loaded
     * (the caller holds tickets for them). Completes on the server thread.
     */
    static CompletableFuture<List<Pair>> captureAfter(TickWork work, World world, Map<Long, Side> before, Bounds bounds) {
        List<Long> keys = new ArrayList<>(before.keySet());
        return work.submit(new TickWork.Task<List<Pair>>() {
            private final List<Pair> pairs = new ArrayList<>();
            private final long[] tileBytes = {0};

            @Override public boolean advance(Budget budget) throws IOException {
                while (pairs.size() < keys.size()) {
                    long key = keys.get(pairs.size());
                    int chunkX = ChunkTickets.chunkX(key), chunkZ = ChunkTickets.chunkZ(key);
                    pairs.add(new Pair(chunkX, chunkZ, before.get(key), side(world.getChunkAt(chunkX, chunkZ), bounds, tileBytes)));
                    if (budget.exhausted()) break;
                }
                return pairs.size() >= keys.size();
            }

            @Override public List<Pair> result() { return pairs; }
        });
    }

    private static void release(ChunkHold first, ChunkHold second) {
        first.close();
        second.close();
    }

    private static void onServerThread(JavaPlugin plugin, Runnable task) {
        if (Bukkit.isPrimaryThread()) task.run();
        else Bukkit.getScheduler().runTask(plugin, task);
    }

    private static Throwable unwrap(Throwable error) { return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error; }

    /** Captures both sides of a few chunks per tick, so a large campus never costs one long tick. */
    private static final class Capture implements TickWork.Task<Captured> {
        private final World campus;
        private final World blueprint;
        private final Bounds bounds;
        private final List<int[]> coordinates;
        private final LongSupplier sequence;
        private final List<Pair> pairs = new ArrayList<>();
        private final long[] tileBytes = {0};
        private long capturedAt;
        private boolean started;

        private Capture(World campus, World blueprint, Bounds bounds, List<int[]> coordinates, LongSupplier sequence) {
            this.campus = campus;
            this.blueprint = blueprint;
            this.bounds = bounds;
            this.coordinates = coordinates;
            this.sequence = sequence;
        }

        @Override
        public boolean advance(Budget budget) throws IOException {
            if (!started) { capturedAt = sequence.getAsLong(); started = true; }
            while (pairs.size() < coordinates.size()) {
                int[] chunk = coordinates.get(pairs.size());
                pairs.add(new Pair(chunk[0], chunk[1], side(blueprint.getChunkAt(chunk[0], chunk[1]), bounds, tileBytes),
                        side(campus.getChunkAt(chunk[0], chunk[1]), bounds, tileBytes)));
                if (budget.exhausted()) break;
            }
            return pairs.size() >= coordinates.size();
        }

        @Override public Captured result() { return new Captured(pairs, capturedAt); }
    }

    /** Compares captured pairs off the server thread and completes on the server thread. */
    static CompletableFuture<Result> compareLater(JavaPlugin plugin, List<Pair> pairs, Bounds bounds, int limit, long sequence) {
        CompletableFuture<Result> result = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Result compared = compare(pairs, bounds, limit, sequence);
                Bukkit.getScheduler().runTask(plugin, () -> result.complete(compared));
            } catch (Exception exception) {
                Bukkit.getScheduler().runTask(plugin, () -> result.completeExceptionally(exception));
            }
        });
        return result;
    }

    /** Captures one loaded chunk. Must run on the server thread. */
    static Side side(Chunk chunk, Bounds bounds, long[] tileBytes) throws IOException {
        Map<Integer, BlockSnapshot> tiles = new HashMap<>();
        for (BlockState state : chunk.getTileEntities(false)) {
            if (state.getY() < bounds.minimumY() || state.getY() > bounds.maximumY() || !bounds.inside(state.getX(), state.getY(), state.getZ())) continue;
            BlockSnapshot snapshot = BukkitBlueprintBlocks.capture(state.getBlock());
            tileBytes[0] += snapshot.structureLength();
            if (tileBytes[0] > MAXIMUM_TILE_BYTES) {
                throw new IOException("This area has too many chests, signs or other special blocks to check at once. Ask a moderator for help.");
            }
            tiles.put(index(state.getX() & 15, state.getY() - bounds.minimumY(), state.getZ() & 15), snapshot);
        }
        return new Side(chunk.getChunkSnapshot(false, false, false, false), Map.copyOf(tiles));
    }

    static Result compare(List<Pair> pairs, Bounds bounds, int limit, long sequence) throws IOException {
        List<BlockChange> changes = new ArrayList<>();
        Set<String> clean = new HashSet<>();
        for (Pair pair : pairs) {
            int found = changes.size();
            ChunkSnapshot before = pair.before().snapshot();
            ChunkSnapshot after = pair.after().snapshot();
            for (int sectionY = bounds.minimumY(); sectionY <= bounds.maximumY(); sectionY = ((sectionY >> 4) + 1) << 4) {
                int section = (sectionY - bounds.minimumHeight()) >> 4;
                if (before.isSectionEmpty(section) && after.isSectionEmpty(section)) continue;
                int sectionTop = Math.min(bounds.maximumY(), (((sectionY >> 4) + 1) << 4) - 1);
                for (int blockY = sectionY; blockY <= sectionTop; blockY++) {
                    for (int localZ = 0; localZ < 16; localZ++) {
                        for (int localX = 0; localX < 16; localX++) {
                            int blockX = (pair.chunkX() << 4) + localX;
                            int blockZ = (pair.chunkZ() << 4) + localZ;
                            if (!bounds.inside(blockX, blockY, blockZ)) continue;
                            int key = index(localX, blockY - bounds.minimumY(), localZ);
                            BlockSnapshot tileBefore = pair.before().tiles().get(key);
                            BlockSnapshot tileAfter = pair.after().tiles().get(key);
                            BlockSnapshot from;
                            BlockSnapshot to;
                            if (tileBefore != null || tileAfter != null) {
                                from = tileBefore != null ? tileBefore : plain(before, localX, blockY, localZ);
                                to = tileAfter != null ? tileAfter : plain(after, localX, blockY, localZ);
                                if (from.equals(to)) continue;
                            } else {
                                BlockData fromData = before.getBlockData(localX, blockY, localZ);
                                BlockData toData = after.getBlockData(localX, blockY, localZ);
                                if (fromData.equals(toData)) continue;
                                from = new BlockSnapshot(fromData.getAsString(), null);
                                to = new BlockSnapshot(toData.getAsString(), null);
                                if (from.equals(to)) continue;
                            }
                            changes.add(new BlockChange(new BlockPosition(blockX, blockY, blockZ), from, to));
                            if (changes.size() > limit) {
                                throw new IOException("More than " + limit + " blocks changed, which is too much to handle at once. Ask a moderator for help.");
                            }
                        }
                    }
                }
            }
            if (changes.size() == found) clean.add(pair.chunkX() + "," + pair.chunkZ());
        }
        return new Result(List.copyOf(changes), Set.copyOf(clean), sequence);
    }

    /** One block of a captured chunk, including its chest, sign or other block entity data. Safe on any thread. */
    static BlockSnapshot blockAt(Side side, Bounds bounds, BlockPosition position) {
        int localX = position.blockX() & 15;
        int localZ = position.blockZ() & 15;
        BlockSnapshot tile = side.tiles().get(index(localX, position.blockY() - bounds.minimumY(), localZ));
        return tile != null ? tile : plain(side.snapshot(), localX, position.blockY(), localZ);
    }

    private static BlockSnapshot plain(ChunkSnapshot snapshot, int localX, int blockY, int localZ) {
        return new BlockSnapshot(snapshot.getBlockData(localX, blockY, localZ).getAsString(), null);
    }

    private static int index(int localX, int offsetY, int localZ) { return (offsetY << 8) | (localZ << 4) | localX; }

    private static int[] chunk(String value) {
        String[] parts = value.split(",");
        if (parts.length != 2) throw new IllegalArgumentException("Invalid saved chunk coordinate.");
        return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
    }
}
