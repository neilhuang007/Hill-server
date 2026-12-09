package org.thehill.hill175.minigames.plugins;

import java.util.List;
import net.xtb7.jumpPad.JumpPadRegistry;
import net.xtb7.jumpPad.type.JumpPadData;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.ExplosionPrimeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** Configures JumpPad pressure plates in the MinigamesCore TNT Jump arena. */
final class JumpBoard implements Listener {
    private static final int X = 160;
    private static final int Y = 96;
    private final JavaPlugin hill;
    private final World world;
    private final SpleefRunGames core;
    private final JumpPadData.Relative pad = new JumpPadData.Relative(.64f, .30f, true, null, null, null);
    private BukkitTask deckRemoval;

    JumpBoard(JavaPlugin hill, World world, SpleefRunGames core) {
        this.hill = hill;
        this.world = world;
        this.core = core;
    }

    void reset() {
        if (deckRemoval != null) deckRemoval.cancel();
        for (int x = -12; x <= 12; x += 3) {
            for (int z = -12; z <= 12; z += 3) {
                Block tile = world.getBlockAt(X + x, Y, z);
                tile.setType(Material.TNT, false);
                Block plate = tile.getRelative(BlockFace.UP);
                boolean armed = z == -12 || (x + z) % 9 == 0;
                plate.setType(armed ? Material.STONE_PRESSURE_PLATE : Material.AIR, false);
                if (armed) JumpPadRegistry.Companion.add(pad, plate.getLocation());
                else JumpPadRegistry.Companion.remove(plate.getLocation());
            }
        }
        deck(Material.POLISHED_DEEPSLATE);
    }

    void open(List<Player> players) {
        for (Player player : players) {
            if (core.isPlaying(player, "tnt_jump")) {
                player.getInventory().setItem(0, new ItemStack(Material.STONE_PRESSURE_PLATE, 32));
                player.getInventory().setHeldItemSlot(0);
                player.sendMessage("Step on a plate to launch. Place spare plates on bare TNT. The start deck drops in four seconds.");
            }
        }
        deckRemoval = hill.getServer().getScheduler().runTaskLater(hill, () -> deck(Material.AIR), 80);
    }

    private void deck(Material material) {
        for (int x = -13; x <= 13; x++) {
            for (int z = -15; z <= -14; z++) world.getBlockAt(X + x, Y, z).setType(material, false);
        }
    }

    boolean validPlacement(BlockPlaceEvent event) {
        Block plate = event.getBlockPlaced();
        return plate.getType() == Material.STONE_PRESSURE_PLATE && tile(plate.getRelative(BlockFace.DOWN))
                && plate.getRelative(BlockFace.DOWN).getType() == Material.TNT
                && core.isPlaying(event.getPlayer(), "tnt_jump");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (validPlacement(event)) JumpPadRegistry.Companion.add(pad, event.getBlockPlaced().getLocation());
    }

    private boolean tile(Block block) {
        int x = block.getX() - X;
        int z = block.getZ();
        return block.getWorld().equals(world) && block.getY() == Y && Math.abs(x) <= 12 && Math.abs(z) <= 12
                && x % 3 == 0 && z % 3 == 0;
    }

    @EventHandler
    public void onPrime(TNTPrimeEvent event) {
        Block block = event.getBlock();
        if (!world.equals(block.getWorld())) return;
        if (!tile(block) || event.getCause() != TNTPrimeEvent.PrimeCause.REDSTONE) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawn(EntitySpawnEvent event) {
        if (!(event.getEntity() instanceof TNTPrimed tnt) || !world.equals(tnt.getWorld())) return;
        Block ignited = event.getLocation().getBlock();
        hill.getServer().getScheduler().runTask(hill, () -> {
            tnt.remove();
            if (!tile(ignited)) return;
            Block plate = ignited.getRelative(BlockFace.UP);
            JumpPadRegistry.Companion.remove(plate.getLocation());
            if (plate.getType() == Material.STONE_PRESSURE_PLATE) plate.setType(Material.AIR, false);
        });
    }

    @EventHandler
    public void onExplosion(ExplosionPrimeEvent event) {
        if (event.getEntity() instanceof TNTPrimed tnt && world.equals(tnt.getWorld())) {
            event.setCancelled(true);
            tnt.remove();
        }
    }

    void close() {
        if (deckRemoval != null) deckRemoval.cancel();
        HandlerList.unregisterAll(this);
    }
}
