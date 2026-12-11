package org.thehill.hill175.minigames.plugins;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import tntrun.TNTRun;
import tntrun.arena.Arena;
import tntrun.arena.structure.StructureManager;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * TNT Jump is played on TNT Run maps with gold launch plates scattered over every floor.
 * The plates sit on the floor blocks that TNTRun removes, so they are put back whenever the arena is idle.
 */
public final class TntJumpPads implements AutoCloseable {
    private static final Set<Material> FLOORS = EnumSet.of(Material.SAND, Material.RED_SAND, Material.GRAVEL,
            Material.SUSPICIOUS_SAND, Material.SUSPICIOUS_GRAVEL);
    private static final Material PAD = Material.LIGHT_WEIGHTED_PRESSURE_PLATE;
    private static final int SPACING = 5;
    private static final long PERIOD_TICKS = 40L;

    private final List<String> arenas;
    private final Map<String, List<Block>> pads = new HashMap<>();
    private final BukkitTask task;

    public TntJumpPads(JavaPlugin plugin, List<String> arenas) {
        this.arenas = List.copyOf(arenas);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::restore, PERIOD_TICKS, PERIOD_TICKS);
    }

    /** True for the worlds that hold a TNT Jump arena; JumpPad launches players only there. */
    public boolean owns(World world) {
        if (world == null) return false;
        for (String name : arenas) {
            Arena arena = arena(name);
            if (arena != null && world.getName().equals(arena.getStructureManager().getWorldName())) return true;
        }
        return false;
    }

    private static Arena arena(String name) {
        TNTRun plugin = TNTRun.getInstance();
        return plugin == null || plugin.amanager == null ? null : plugin.amanager.getArenaByName(name);
    }

    private void restore() {
        for (String name : arenas) {
            Arena arena = arena(name);
            if (arena == null) continue;
            var status = arena.getStatusManager();
            if (!status.isArenaEnabled() || status.isArenaRunning() || status.isArenaRegenerating()) continue;
            List<Block> spots = pads.computeIfAbsent(name, ignored -> scan(arena.getStructureManager()));
            for (Block pad : spots) {
                if (!pad.getWorld().isChunkLoaded(pad.getX() >> 4, pad.getZ() >> 4)) continue;
                if (pad.getType().isAir() && FLOORS.contains(pad.getRelative(0, -1, 0).getType())) {
                    pad.setType(PAD, false);
                }
            }
        }
    }

    /** Every floor block that rests on TNT and has air above is a floor top; a staggered grid of them gets plates. */
    private static List<Block> scan(StructureManager structure) {
        World world = structure.getWorld();
        List<Block> spots = new ArrayList<>();
        if (world == null) return spots;
        Vector low = Vector.getMinimum(structure.getP1(), structure.getP2());
        Vector high = Vector.getMaximum(structure.getP1(), structure.getP2());
        for (int x = low.getBlockX(); x <= high.getBlockX(); x++) {
            for (int z = low.getBlockZ(); z <= high.getBlockZ(); z++) {
                for (int y = high.getBlockY() - 1; y > low.getBlockY(); y--) {
                    Block floor = world.getBlockAt(x, y, z);
                    if (!FLOORS.contains(floor.getType())) continue;
                    if (floor.getRelative(0, -1, 0).getType() != Material.TNT) continue;
                    Block above = floor.getRelative(0, 1, 0);
                    if (!above.getType().isAir() && above.getType() != PAD) continue;
                    int shift = Math.floorMod(y, SPACING);
                    if (Math.floorMod(x + shift, SPACING) == 0 && Math.floorMod(z + 2 * shift, SPACING) == 0) spots.add(above);
                }
            }
        }
        return spots;
    }

    @Override
    public void close() {
        task.cancel();
        pads.clear();
    }
}
