package org.thehill.hill175.blueprint;

import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Plugin chunk tickets with a reference count. A plugin holds at most one ticket per chunk, so two blueprint jobs
 * that need the same chunk must share it: the ticket is added by the first job and removed by the last. Server
 * thread only.
 */
final class ChunkTickets {
    private final JavaPlugin plugin;
    private final Map<UUID, Map<Long, Integer>> held = new HashMap<>();

    ChunkTickets(JavaPlugin plugin) { this.plugin = plugin; }

    static long key(int chunkX, int chunkZ) { return ((long) chunkZ << 32) | (chunkX & 0xffffffffL); }
    static int chunkX(long key) { return (int) key; }
    static int chunkZ(long key) { return (int) (key >> 32); }

    void acquire(World world, int chunkX, int chunkZ) {
        Map<Long, Integer> counts = held.computeIfAbsent(world.getUID(), ignored -> new HashMap<>());
        if (counts.merge(key(chunkX, chunkZ), 1, Integer::sum) == 1) world.addPluginChunkTicket(chunkX, chunkZ, plugin);
    }

    void release(World world, int chunkX, int chunkZ) {
        Map<Long, Integer> counts = held.get(world.getUID());
        if (counts == null) return;
        long key = key(chunkX, chunkZ);
        Integer count = counts.get(key);
        if (count == null) return;
        if (count > 1) { counts.put(key, count - 1); return; }
        counts.remove(key);
        if (counts.isEmpty()) held.remove(world.getUID());
        world.removePluginChunkTicket(chunkX, chunkZ, plugin);
    }
}
