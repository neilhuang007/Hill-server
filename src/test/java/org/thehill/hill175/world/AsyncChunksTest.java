package org.thehill.hill175.world;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

final class AsyncChunksTest {
    private final Plugin plugin = mock(Plugin.class);
    private final World world = mock(World.class);
    private final AtomicBoolean loaded = new AtomicBoolean();
    private final AtomicInteger loadRequests = new AtomicInteger();

    private void stubLoading(boolean loadingSucceeds) {
        when(world.isChunkLoaded(anyInt(), anyInt())).thenAnswer(call -> loaded.get());
        when(world.getChunkAtAsyncUrgently(anyInt(), anyInt())).thenAnswer(call -> {
            loadRequests.incrementAndGet();
            if (loadingSucceeds) {
                loaded.set(true);
            }
            return CompletableFuture.completedFuture(mock(Chunk.class));
        });
    }

    @Test
    void runsTheReadsAtOnceWhenEveryChunkIsLoaded() throws Exception {
        loaded.set(true);
        stubLoading(true);
        AtomicInteger passes = new AtomicInteger();

        String result = AsyncChunks.whenLoaded(plugin, WorldTestSupport.inlineMainThread(), world, access -> {
            passes.incrementAndGet();
            access.require(world, 100, 100);
            return "read";
        }).get();

        assertEquals("read", result);
        assertEquals(1, passes.get());
        assertEquals(0, loadRequests.get(), "nothing is loaded when nothing is missing");
        verify(world, never()).addPluginChunkTicket(anyInt(), anyInt(), eq(plugin));
    }

    @Test
    void loadsAndPinsTheMissingChunkAndItsNeighboursThenReadsAgain() throws Exception {
        stubLoading(true);
        AtomicInteger passes = new AtomicInteger();

        String result = AsyncChunks.whenLoaded(plugin, WorldTestSupport.inlineMainThread(), world, access -> {
            passes.incrementAndGet();
            access.require(world, 100, 100);
            return "read";
        }).get();

        assertEquals("read", result);
        assertEquals(2, passes.get(), "the first pass stopped at the unloaded chunk");
        assertEquals(9, loadRequests.get(), "the chunk and its eight neighbours are requested");
        verify(world, times(9)).addPluginChunkTicket(anyInt(), anyInt(), eq(plugin));
        verify(world, times(9)).removePluginChunkTicket(anyInt(), anyInt(), eq(plugin));
        verify(world).addPluginChunkTicket(6, 6, plugin);
        verify(world).addPluginChunkTicket(5, 5, plugin);
        verify(world).addPluginChunkTicket(7, 7, plugin);
    }

    @Test
    void fallsBackToUnguardedReadsWhenAChunkNeverLoads() throws Exception {
        stubLoading(false);
        AtomicInteger passes = new AtomicInteger();

        String result = AsyncChunks.whenLoaded(plugin, WorldTestSupport.inlineMainThread(), world, access -> {
            passes.incrementAndGet();
            access.require(world, 100, 100);
            return "read";
        }).get();

        assertEquals("read", result);
        assertEquals(7, passes.get(), "six guarded rounds, then one unguarded read");
        verify(world, times(9)).removePluginChunkTicket(anyInt(), anyInt(), eq(plugin));
    }

    @Test
    void releasesTicketsAndReportsAFailureFromTheReads() {
        stubLoading(true);
        AtomicInteger passes = new AtomicInteger();

        CompletableFuture<String> future = AsyncChunks.whenLoaded(plugin, WorldTestSupport.inlineMainThread(), world, access -> {
            access.require(world, 100, 100);
            if (passes.incrementAndGet() > 0) {
                throw new IllegalStateException("bad block data");
            }
            return "never";
        });

        ExecutionException failure = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertTrue(future.isCompletedExceptionally());
        verify(world, times(9)).removePluginChunkTicket(anyInt(), anyInt(), eq(plugin));
    }

    @Test
    void theUnguardedAccessNeverStopsAReadPass() {
        AsyncChunks.ChunkAccess.UNGUARDED.require(world, 100, 100);

        verify(world, never()).isChunkLoaded(anyInt(), anyInt());
    }
}
