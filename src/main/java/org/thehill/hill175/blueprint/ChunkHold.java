package org.thehill.hill175.blueprint;

import org.bukkit.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Loads the chunks one blueprint job needs without blocking the server thread, and keeps them loaded with plugin
 * tickets until the job closes the hold. Each chunk is requested once, however often the job asks for it.
 */
final class ChunkHold implements BudgetedMerge.ChunkLoader, AutoCloseable {
    private final ChunkTickets tickets;
    private final World world;
    private final Map<Long, CompletableFuture<?>> requests = new HashMap<>();
    private final List<Long> acquired = new ArrayList<>();
    private boolean closed;

    ChunkHold(ChunkTickets tickets, World world) {
        this.tickets = tickets;
        this.world = world;
    }

    World world() { return world; }

    @Override
    public CompletableFuture<?> load(int chunkX, int chunkZ) {
        long key = ChunkTickets.key(chunkX, chunkZ);
        CompletableFuture<?> existing = requests.get(key);
        if (existing != null) return existing;
        CompletableFuture<?> request = world.getChunkAtAsync(chunkX, chunkZ).thenApply(chunk -> {
            if (closed) return chunk;
            tickets.acquire(world, chunkX, chunkZ);
            acquired.add(key);
            return chunk;
        });
        requests.put(key, request);
        return request;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (long key : acquired) tickets.release(world, ChunkTickets.chunkX(key), ChunkTickets.chunkZ(key));
        acquired.clear();
    }
}
