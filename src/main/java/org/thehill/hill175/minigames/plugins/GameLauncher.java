package org.thehill.hill175.minigames.plugins;

import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntSupplier;

/** Sends players into one published game plugin. The plugin owns the lobby, rounds and the finish. */
public interface GameLauncher extends AutoCloseable {
    record JoinResult(boolean joined, String message) {
        public static JoinResult success() {
            return new JoinResult(true, "");
        }

        public static JoinResult failure(String message) {
            return new JoinResult(false, message);
        }
    }

    /**
     * One arena that can take players now. Every player of a batch joins the same opening, and its seats are read
     * live so the batch stops as soon as the arena fills or its round begins.
     */
    record Opening(IntSupplier freeSeats, Function<Player, JoinResult> entry) {
        public int seats() {
            return Math.max(0, freeSeats.getAsInt());
        }

        public JoinResult join(Player player) {
            return entry.apply(player);
        }
    }

    /** The plugin is enabled and at least one of this game's arenas is loaded and enabled. */
    boolean available();

    /** Players currently inside this game's arenas. */
    int playing();

    boolean playing(Player player);

    JoinResult join(Player player);

    void leave(Player player);

    /** The fewest players any arena of this game needs to start a round. Solo games start at once. */
    default int minPlayers() {
        return 1;
    }

    /** An arena that is counting down to a round and still has room. */
    default Optional<Opening> startingArena() {
        return Optional.empty();
    }

    /** True when an arena is free to host a new round, however many players are waiting. */
    default boolean hasIdleArena() {
        return false;
    }

    /** A free arena that {@code waiting} more players would bring up to its minimum, ready for a whole batch. */
    default Optional<Opening> idleArena(int waiting) {
        return Optional.empty();
    }

    /** Points the plugin's own exit or lobby at the hub so players come back there when a game ends. */
    default void returnTo(Location hub) {
    }

    @Override
    default void close() {
    }
}
