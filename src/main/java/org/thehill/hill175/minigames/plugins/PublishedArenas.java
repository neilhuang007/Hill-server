package org.thehill.hill175.minigames.plugins;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.entity.Player;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;

public final class PublishedArenas implements Listener, AutoCloseable {
    private final JavaPlugin hill;
    private final Location hub;
    private final Map<String, PublishedGame> games = new HashMap<>();
    private final Map<UUID, String> active = new HashMap<>();
    private World world;
    private JumpBoard jump;

    public PublishedArenas(JavaPlugin hill, Location hub) {
        this.hill = hill;
        this.hub = hub;
    }

    public void prepare() {
        var plugins = hill.getServer().getPluginManager();
        world = new WorldCreator("hill175_arenas").generateStructures(false).generator(new ChunkGenerator() {
            @Override
            public Location getFixedSpawnLocation(World created, Random random) {
                return new Location(created, 0.5, 108, -20.5);
            }
        }).createWorld();
        if (world == null) throw new IllegalStateException("Cannot load the Hill arena world");
        world.getBlockAt(0, 107, -21).setType(Material.SMOOTH_QUARTZ, false);
        world.setSpawnLocation(0, 108, -21);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.TNT_EXPLODES, true);
        world.setGameRule(GameRules.BLOCK_DROPS, false);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRules.PVP, false);
        world.setTime(6000);
        world.setStorm(false);
        plugins.registerEvents(this, hill);
        if (plugins.isPluginEnabled("MinigamesCore")) {
            var core = new SpleefRunGames(hill, world, hub);
            register(core, List.of("spleef", "tnt_run"));
            if (supports("spleef") && plugins.isPluginEnabled("JumpPad")) {
                jump = new JumpBoard(hill, world, core);
                plugins.registerEvents(jump, hill);
                games.put("tnt_jump", core);
            }
        }
        if (plugins.isPluginEnabled("BlockParty")) register(new BlockPartyGame(hill, world, hub), List.of("block_party"));
        if (plugins.isPluginEnabled("Parkour")) register(new ParkourGame(hill, world, hub), List.of("parkour"));
        int center = 0;
        for (String id : List.of("spleef", "tnt_jump", "tnt_run", "block_party")) {
            if (supports(id)) ArenaScenery.install(world, id, center);
            center += 160;
        }
        if (games.size() == 5) hill.getLogger().info("Minigame arena ready in the hub server.");
        else hill.getLogger().warning("Available minigames: " + games.keySet());
    }

    private void register(PublishedGame game, List<String> ids) {
        try {
            game.prepare();
            ids.forEach(id -> games.put(id, game));
        } catch (RuntimeException | LinkageError failure) {
            hill.getLogger().log(Level.SEVERE, "Could not prepare " + ids, failure);
        }
    }

    public boolean supports(String id) { return games.containsKey(id); }
    public boolean busy(String id) { return active.containsValue(id); }
    public boolean ownsWorld(World candidate) { return world != null && world.equals(candidate); }

    public void start(String id, List<Player> players, Consumer<Player> finished) {
        PublishedGame game = games.get(id);
        if (game == null) throw new IllegalStateException("Unavailable minigame: " + id);
        players.forEach(player -> active.put(player.getUniqueId(), id));
        if (id.equals("tnt_jump")) jump.reset();
        game.start(id, players, player -> {
            if (active.remove(player.getUniqueId(), id)) finished.accept(player);
        });
        if (id.equals("tnt_jump")) jump.open(players);
    }

    public boolean requestLeave(Player player) {
        String id = active.get(player.getUniqueId());
        if (id == null) return false;
        games.get(id).leave(player);
        return true;
    }

    public void detach(Player player) {
        String id = active.remove(player.getUniqueId());
        if (id != null) games.get(id).leave(player);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBreak(BlockBreakEvent event) {
        var block = event.getBlock();
        if (!ownsWorld(block.getWorld())) return;
        boolean playing = games.get("spleef") instanceof SpleefRunGames core
                && core.isPlaying(event.getPlayer(), "spleef");
        if (!playing || block.getType() != Material.SNOW_BLOCK || block.getY() != 96
                || (long) block.getX() * block.getX() + (long) block.getZ() * block.getZ() > 169) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlace(BlockPlaceEvent event) {
        if (ownsWorld(event.getBlock().getWorld()) && (jump == null || !jump.validPlacement(event))) event.setCancelled(true);
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent event) {
        if (ownsWorld(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void onExplosion(EntityExplodeEvent event) {
        if (ownsWorld(event.getLocation().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void onExplosion(BlockExplodeEvent event) {
        if (ownsWorld(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @Override
    public void close() {
        new HashSet<>(games.values()).forEach(PublishedGame::close);
        if (jump != null) jump.close();
        active.clear();
        HandlerList.unregisterAll(this);
    }
}
