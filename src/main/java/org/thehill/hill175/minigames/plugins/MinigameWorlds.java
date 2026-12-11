package org.thehill.hill175.minigames.plugins;

import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.blueprint.BlueprintExport;
import org.thehill.hill175.blueprint.CampusGameCopy;
import org.thehill.hill175.minigames.arena.CampusArenas;
import org.thehill.hill175.world.WorldModule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.logging.Level;
import java.util.regex.Pattern;

public final class MinigameWorlds {
    public static final String PARKOUR_WORLD = CampusGameCopy.PARKOUR.worldName();
    public static final String BOAT_WORLD = CampusGameCopy.GRAND_PRIX.worldName();
    private static final String TEMPLATES = "world-templates/minigames";
    private static final Pattern NAME = Pattern.compile("[a-z0-9_]+");
    private static final ChunkGenerator VOID = new ChunkGenerator() {
        @Override
        public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 0.5, 96, 0.5);
        }
    };

    private final JavaPlugin plugin;
    private final WorldModule worlds;
    private final Map<String, World> loaded = new HashMap<>();

    public MinigameWorlds(JavaPlugin plugin, WorldModule worlds) {
        this.plugin = plugin;
        this.worlds = worlds;
    }

    public void load() {
        try {
            BlueprintExport export = BlueprintExport.current(plugin.getDataFolder().toPath().resolve("blueprint"));
            plugin.getLogger().info("Preparing Hill minigames from approved blueprint revision " + export.revision());
            for (CampusGameCopy game : CampusGameCopy.values()) loadCampus(game, export);
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "Hill minigames need a readable approved blueprint export.", failure);
        }
        for (String name : plugin.getConfig().getStringList("minigames.template-worlds")) {
            try {
                loadTemplate(name);
            } catch (RuntimeException failure) {
                plugin.getLogger().log(Level.WARNING, "Could not load the minigame template " + name, failure);
            }
        }
    }

    public boolean owns(World world) {
        return world != null && loaded.containsKey(world.getName());
    }

    public boolean arenaPrepared(String arenaName) {
        String builtin = CampusArenas.worldForArena(arenaName);
        return builtin == null || loaded.containsKey(builtin);
    }

    public World require(String name) {
        World world = loaded.get(name);
        if (world == null) throw new IllegalStateException("The minigame world " + name + " is not loaded");
        return world;
    }

    private void loadCampus(CampusGameCopy game, BlueprintExport source) {
        try {
            game.prepare(plugin, source);
            World world = create(game.worldName());
            if (game.hasPluginArena()) CampusArenas.install(world);
            loaded.put(game.worldName(), world);
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "Could not load the full campus for " + game.worldName(), failure);
        }
    }

    private void loadTemplate(String name) {
        if (!NAME.matcher(name).matches() || Bukkit.getWorld(name) != null) {
            throw new IllegalArgumentException("Expected an unused world name containing only a-z, 0-9 and _");
        }
        Path folder = Bukkit.getWorldContainer().toPath().resolve(TEMPLATES).resolve(name);
        if (!Files.isRegularFile(folder.resolve("level.dat"))) {
            throw new IllegalArgumentException("Missing level.dat in " + folder);
        }
        worlds.installMinigameWorld(name, folder);
        loaded.put(name, create(name));
    }

    private static World create(String name) {
        World world = Bukkit.getWorld(name);
        if (world == null) world = new WorldCreator(name).generator(VOID).generateStructures(false).createWorld();
        if (world == null) throw new IllegalStateException("Cannot load the minigame world " + name);
        world.setTime(6000L);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world.setGameRule(GameRules.BLOCK_DROPS, false);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRules.KEEP_INVENTORY, true);
        world.setGameRule(GameRules.FALL_DAMAGE, false);
        world.setGameRule(GameRules.PVP, false);
        world.setGameRule(GameRules.TNT_EXPLODES, false);
        world.setGameRule(GameRules.SHOW_ADVANCEMENT_MESSAGES, false);
        world.setPVP(false);
        world.setStorm(false);
        world.setThundering(false);
        return world;
    }
}
