package org.thehill.hill175.minigames.plugins;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class BlockPartyGame implements PublishedGame {
    private static final String ARENA = "hill";
    private static final String COMMAND = "blockparty:blockparty ";
    private static final int FLOOR_Y = 96;
    private static final int FLOOR_CENTER = 480;
    private final JavaPlugin hill;
    private final World world;
    private final Location hubSpawn;
    private final Map<Player, Consumer<Player>> roster = new LinkedHashMap<>();
    private BukkitTask monitor;
    private Path configuredArenas;

    public BlockPartyGame(JavaPlugin hill, World world, Location hubSpawn) {
        this.hill = hill;
        this.world = world;
        this.hubSpawn = hubSpawn.clone();
    }

    @Override
    public void prepare() {
        Plugin blockParty = Bukkit.getPluginManager().getPlugin("BlockParty");
        if (blockParty == null || !blockParty.isEnabled()) {
            throw new IllegalStateException("BlockParty is unavailable");
        }
        Location lobby = new Location(world, FLOOR_CENTER + 0.5, FLOOR_Y + 1, -18.5, 0, 0);
        Location start = new Location(world, FLOOR_CENTER + 0.5, FLOOR_Y + 1, 0.5, 0, 0);
        Location spectator = new Location(world, FLOOR_CENTER + 0.5, FLOOR_Y + 6, 15.5, 180, 0);
        stage(lobby, Material.POLISHED_DEEPSLATE);
        stage(spectator, Material.POLISHED_DEEPSLATE);
        Path settings = blockParty.getDataFolder().toPath().resolve("arenas.yml");
        YamlConfiguration arenas = new YamlConfiguration();
        if (Files.isRegularFile(settings)) {
            try {
                arenas.load(settings.toFile());
            } catch (IOException | InvalidConfigurationException exception) {
                throw new IllegalStateException("Could not read the published BlockParty arenas", exception);
            }
        }
        String key = "arenas." + ARENA + ".";
        arenas.set(key + "activada", true);
        arenas.set(key + "mundo", world.getName());
        arenas.set(key + "suelo.x1", FLOOR_CENTER - 10);
        arenas.set(key + "suelo.x2", FLOOR_CENTER + 10);
        arenas.set(key + "suelo.z1", -10);
        arenas.set(key + "suelo.z2", 10);
        arenas.set(key + "suelo.y", FLOOR_Y);
        arenas.set(key + "sala-espera", lobby);
        arenas.set(key + "inicio", start);
        arenas.set(key + "espectadores", spectator);
        arenas.set(key + "salida", hubSpawn);
        arenas.set(key + "min-jugadores", 2);
        arenas.set(key + "max-jugadores", 8);
        arenas.set(key + "memoria", 0);
        for (int x = FLOOR_CENTER - 10; x <= FLOOR_CENTER + 10; x++) {
            for (int z = -10; z <= 10; z++) {
                world.getBlockAt(x, FLOOR_Y, z).setType(Material.WHITE_WOOL, false);
            }
        }

        // BlockParty requires its native recovery file before it accepts players.
        int tiles = 21 * 21;
        YamlConfiguration backup = new YamlConfiguration();
        backup.set("tamano", tiles);
        backup.set("paleta", List.of(Material.WHITE_WOOL.createBlockData().getAsString()));
        backup.set("bloques", String.join(",", Collections.nCopies(tiles, "0")));
        try {
            arenas.save(settings.toFile());
            backup.save(settings.resolveSibling("suelos").resolve(ARENA + ".yml").toFile());
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not configure the published BlockParty arena", exception);
        }
        var configuration = blockParty.getConfig();
        String commandKey = "comandos-permitidos";
        var permittedCommands = new LinkedHashSet<>(configuration.getStringList(commandKey));
        if (permittedCommands.addAll(List.of("leave", "hub", "lobby", "help", "rules"))) {
            configuration.set(commandKey, List.copyOf(permittedCommands));
            blockParty.saveConfig();
        }
        configuredArenas = settings;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), COMMAND + "reload");
    }

    private void stage(Location position, Material material) {
        int y = position.getBlockY() - 1;
        int x = position.getBlockX();
        int z = position.getBlockZ();
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                world.getBlockAt(x + dx, y, z + dz).setType(material, false);
            }
        }
    }

    @Override
    public void start(String gameId, List<Player> players, Consumer<Player> finished) {
        if (!roster.isEmpty()) throw new IllegalStateException("BlockParty already has players");
        for (Player player : players) {
            Bukkit.dispatchCommand(player, COMMAND + "join " + ARENA);
            if (world.equals(player.getWorld())) {
                roster.put(player, finished);
            } else {
                Bukkit.dispatchCommand(player, COMMAND + "leave");
                finished.accept(player);
            }
        }
        if (roster.size() < 2) {
            List.copyOf(roster.keySet()).forEach(this::leave);
            return;
        }
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), COMMAND + "start " + ARENA);
        monitor = Bukkit.getScheduler().runTaskTimer(hill, this::releaseDeparted, 1L, 1L);
    }

    @Override
    public void leave(Player player) {
        if (!roster.containsKey(player)) return;
        if (player.isOnline()) Bukkit.dispatchCommand(player, COMMAND + "leave");
        release(player);
    }

    private void releaseDeparted() {
        List<Player> departed = new ArrayList<>();
        for (Player player : roster.keySet()) {
            if (!player.isOnline() || !world.equals(player.getWorld())) departed.add(player);
        }
        departed.forEach(this::release);
    }

    private void release(Player player) {
        Consumer<Player> finished = roster.remove(player);
        if (roster.isEmpty() && monitor != null) {
            monitor.cancel();
            monitor = null;
        }
        if (finished != null) finished.accept(player);
    }

    @Override
    public void close() {
        List.copyOf(roster.keySet()).forEach(this::leave);
        if (configuredArenas == null || !Files.isRegularFile(configuredArenas)) return;
        try {
            // The vendor loads arenas during enable, before Hill creates its arena world.
            YamlConfiguration arenas = new YamlConfiguration();
            arenas.load(configuredArenas.toFile());
            arenas.set("arenas." + ARENA, null);
            arenas.save(configuredArenas.toFile());
        } catch (IOException | InvalidConfigurationException exception) {
            hill.getLogger().log(Level.WARNING, "Could not clear Hill's BlockParty arena for restart", exception);
        }
    }
}
