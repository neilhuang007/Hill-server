package org.thehill.hill175.minigames.plugins;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * BlockParty keeps its classes private and holds its waiting room and floor in one world, so presence in its arena
 * worlds stands in for its rounds: an empty arena is idle, and anyone inside means a round is forming or running.
 * Joins that keep being refused while players are inside mark the arena as running until it empties.
 */
public final class BlockPartyLauncher implements GameLauncher {
    private static final String PLUGIN = "BlockParty";
    private static final int DEFAULT_MINIMUM = 2;
    private static final int DEFAULT_MAXIMUM = 16;
    private static final int REFUSALS_BEFORE_RUNNING = 2;

    private final JavaPlugin hill;
    private final List<String> arenas;
    private final BlockPartyWorlds worlds;
    private int refusals;

    public BlockPartyLauncher(JavaPlugin hill, List<String> arenas) {
        this.hill = hill;
        this.arenas = List.copyOf(arenas);
        worlds = new BlockPartyWorlds(arenas, hill.getLogger());
    }

    @Override
    public boolean available() {
        Set<String> names = worlds.names();
        return Bukkit.getPluginManager().isPluginEnabled(PLUGIN) && !names.isEmpty()
                && names.stream().allMatch(name -> Bukkit.getWorld(name) != null);
    }

    @Override
    public int playing() {
        return present();
    }

    @Override
    public boolean playing(Player player) {
        return worlds.names().contains(player.getWorld().getName());
    }

    @Override
    public int minPlayers() {
        return Math.max(1, setting("jugadores.minimo", DEFAULT_MINIMUM));
    }

    @Override
    public Optional<Opening> startingArena() {
        return present() > 0 && seats() > 0 ? Optional.of(opening()) : Optional.empty();
    }

    @Override
    public boolean hasIdleArena() {
        return available() && present() == 0;
    }

    @Override
    public Optional<Opening> idleArena(int waiting) {
        return hasIdleArena() && waiting >= minPlayers() ? Optional.of(opening()) : Optional.empty();
    }

    @Override
    public JoinResult join(Player player) {
        for (String arena : arenas) {
            player.performCommand("blockparty join " + arena);
            if (!playing(player)) continue;
            refusals = 0;
            return JoinResult.success();
        }
        refusals++;
        return JoinResult.failure("Block Party is full or a round is in progress.");
    }

    @Override
    public void leave(Player player) {
        if (playing(player)) player.performCommand("blockparty leave");
    }

    @Override
    public void returnTo(Location hub) {
        BlockPartyExits.apply(hill, arenas, hub);
    }

    private Opening opening() {
        return new Opening(this::seats, this::join);
    }

    private int seats() {
        if (running()) return 0;
        int maximum = Math.max(minPlayers(), setting("jugadores.maximo", DEFAULT_MAXIMUM));
        return maximum - present();
    }

    /** Players are inside and joins keep being refused. */
    private boolean running() {
        return present() > 0 && refusals >= REFUSALS_BEFORE_RUNNING;
    }

    /** Players inside the arena worlds. An empty arena forgets the refusals that marked it as running. */
    private int present() {
        int players = worlds.names().stream().map(Bukkit::getWorld).filter(Objects::nonNull).mapToInt(World::getPlayerCount).sum();
        if (players == 0) refusals = 0;
        return players;
    }

    private static int setting(String path, int fallback) {
        Plugin blockParty = Bukkit.getPluginManager().getPlugin(PLUGIN);
        return blockParty == null ? fallback : blockParty.getConfig().getInt(path, fallback);
    }
}
