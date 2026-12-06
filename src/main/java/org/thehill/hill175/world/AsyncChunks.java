package org.thehill.hill175.world;

import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Lets block reads that may touch unloaded chunks run without loading them on the server thread.
 * A read pass that meets an unloaded chunk stops, the chunk (and its neighbours) are loaded
 * asynchronously and pinned with a plugin ticket, and the pass runs again on the server thread.
 */
final class AsyncChunks {
    private static final int MAX_LOAD_ROUNDS = 6;
    private static final ChunkAccess GUARDED = new ChunkAccess(true);

    private AsyncChunks() {
    }

    /** Thrown inside a guarded read pass when a chunk is not loaded yet. Carries no stack trace. */
    static final class ChunkMiss extends RuntimeException {
        private final int chunkX;
        private final int chunkZ;

        private ChunkMiss(int chunkX, int chunkZ) {
            super("Chunk " + chunkX + ", " + chunkZ + " is not loaded.", null, false, false);
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }

    /** Passed to code that reads blocks. The unguarded instance lets reads load chunks synchronously. */
    static final class ChunkAccess {
        static final ChunkAccess UNGUARDED = new ChunkAccess(false);
        private final boolean guarded;

        private ChunkAccess(boolean guarded) {
            this.guarded = guarded;
        }

        /** Aborts a guarded read pass unless the chunk holding this column is loaded. */
        void require(World world, int blockX, int blockZ) {
            if (!guarded) {
                return;
            }
            int chunkX = blockX >> 4;
            int chunkZ = blockZ >> 4;
            if (!world.isChunkLoaded(chunkX, chunkZ)) {
                throw new ChunkMiss(chunkX, chunkZ);
            }
        }
    }

    /**
     * Runs the reads on the server thread once every chunk they need is loaded. The future
     * completes on the server thread.
     */
    static <T> CompletableFuture<T> whenLoaded(Plugin plugin, MainThread main, World world,
                                              Function<ChunkAccess, T> reads) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Set<Long> pinned = new HashSet<>();
        main.execute(() -> attempt(plugin, main, world, reads, result, pinned, 0));
        return result;
    }

    private static <T> void attempt(Plugin plugin, MainThread main, World world, Function<ChunkAccess, T> reads,
                                    CompletableFuture<T> result, Set<Long> pinned, int round) {
        ChunkAccess access = round >= MAX_LOAD_ROUNDS ? ChunkAccess.UNGUARDED : GUARDED;
        try {
            T value = reads.apply(access);
            unpin(plugin, world, pinned);
            result.complete(value);
        } catch (ChunkMiss miss) {
            loadAround(plugin, world, miss, pinned).whenComplete((ignored, failure) ->
                    main.execute(() -> continueAfterLoad(plugin, main, world, reads, result, pinned, round, failure)));
        } catch (RuntimeException failure) {
            unpin(plugin, world, pinned);
            result.completeExceptionally(failure);
        }
    }

    private static <T> void continueAfterLoad(Plugin plugin, MainThread main, World world,
                                             Function<ChunkAccess, T> reads, CompletableFuture<T> result,
                                             Set<Long> pinned, int round, Throwable failure) {
        if (failure != null) {
            unpin(plugin, world, pinned);
            result.completeExceptionally(failure);
            return;
        }
        attempt(plugin, main, world, reads, result, pinned, round + 1);
    }

    private static CompletableFuture<Void> loadAround(Plugin plugin, World world, ChunkMiss miss, Set<Long> pinned) {
        List<CompletableFuture<?>> loads = new ArrayList<>();
        for (int x = miss.chunkX - 1; x <= miss.chunkX + 1; x++) {
            for (int z = miss.chunkZ - 1; z <= miss.chunkZ + 1; z++) {
                if (pinned.add(key(x, z))) {
                    world.addPluginChunkTicket(x, z, plugin);
                }
                loads.add(world.getChunkAtAsyncUrgently(x, z));
            }
        }
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new));
    }

    private static void unpin(Plugin plugin, World world, Set<Long> pinned) {
        for (long key : pinned) {
            world.removePluginChunkTicket((int) (key >> 32), (int) key, plugin);
        }
        pinned.clear();
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }
}
