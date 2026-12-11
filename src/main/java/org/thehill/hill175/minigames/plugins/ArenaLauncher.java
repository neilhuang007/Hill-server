package org.thehill.hill175.minigames.plugins;

import org.bukkit.entity.Player;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Shared joining rules for the TNTRun and Spleef plugins, which expose the same arena API under different packages. */
abstract class ArenaLauncher implements GameLauncher {
    private static final Comparator<ArenaState> PREFERENCE =
            Comparator.comparing(ArenaState::starting).thenComparingInt(ArenaState::players);
    private static final Comparator<ArenaState> MOST_PLAYERS = Comparator.comparingInt(ArenaState::players);
    private static final int DEFAULT_MINIMUM = 2;

    private final String title;
    private final String command;
    private final List<String> arenas;
    private String lastArena;

    ArenaLauncher(String title, String command, List<String> arenas) {
        this.title = title;
        this.command = command;
        this.arenas = List.copyOf(arenas);
    }

    abstract Optional<ArenaState> state(String arenaName);

    abstract Optional<String> arenaOf(Player player);

    private List<ArenaState> states() {
        return arenas.stream().map(this::state).flatMap(Optional::stream).toList();
    }

    @Override
    public boolean available() {
        return states().stream().anyMatch(ArenaState::enabled);
    }

    @Override
    public int playing() {
        return states().stream().mapToInt(ArenaState::players).sum();
    }

    @Override
    public boolean playing(Player player) {
        return arenaOf(player).filter(arenas::contains).isPresent();
    }

    @Override
    public int minPlayers() {
        return states().stream().filter(ArenaState::enabled).mapToInt(ArenaLauncher::minimumOf).min().orElse(DEFAULT_MINIMUM);
    }

    @Override
    public Optional<Opening> startingArena() {
        return states().stream().filter(arena -> arena.joinable() && arena.starting()).max(MOST_PLAYERS).map(this::opening);
    }

    @Override
    public boolean hasIdleArena() {
        return states().stream().anyMatch(ArenaState::idle);
    }

    @Override
    public Optional<Opening> idleArena(int waiting) {
        return states().stream().filter(ArenaState::idle).filter(arena -> arena.players() + waiting >= minimumOf(arena))
                .max(MOST_PLAYERS.thenComparing(arena -> !arena.name().equals(lastArena))).map(this::opening);
    }

    @Override
    public JoinResult join(Player player) {
        List<ArenaState> enabled = states().stream().filter(ArenaState::enabled).toList();
        if (enabled.isEmpty()) return JoinResult.failure(title + " is not available right now.");
        Optional<ArenaState> target = enabled.stream().filter(ArenaState::joinable).max(PREFERENCE);
        if (target.isEmpty()) return JoinResult.failure(busyMessage(enabled));
        return joinArena(player, target.get().name());
    }

    @Override
    public void leave(Player player) {
        if (playing(player)) player.performCommand(command + " leave");
    }

    private Opening opening(ArenaState arena) {
        String name = arena.name();
        return new Opening(() -> seatsIn(name), player -> joinArena(player, name));
    }

    private int seatsIn(String arenaName) {
        return state(arenaName).filter(ArenaState::joinable).map(ArenaState::seats).orElse(0);
    }

    private JoinResult joinArena(Player player, String arenaName) {
        player.performCommand(command + " join " + arenaName);
        if (playing(player)) {
            lastArena = arenaName;
            return JoinResult.success();
        }
        return JoinResult.failure(title + " could not be joined. Please try again in a moment.");
    }

    private static int minimumOf(ArenaState arena) {
        return Math.max(1, arena.minPlayers());
    }

    private String busyMessage(List<ArenaState> enabled) {
        if (enabled.stream().anyMatch(arena -> arena.running() || arena.regenerating())) {
            return "A round of " + title + " is in progress and ends soon. Try again in a moment.";
        }
        return "Every " + title + " arena is full. Try again in a moment.";
    }
}
