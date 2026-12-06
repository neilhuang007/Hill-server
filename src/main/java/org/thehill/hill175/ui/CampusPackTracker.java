package org.thehill.hill175.ui;

import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Remembers, for each connection, how the optional campus map pack is doing. A player who declines is never asked
 * again, a failed or stalled download may be offered again at most once per {@link #retryInterval}, and a pack that
 * already loaded opens the map directly. The class is not thread safe; use it from the main server thread.
 */
final class CampusPackTracker {
    static final Duration retryInterval = Duration.ofMinutes(1);
    private final Map<UUID, State> states = new HashMap<>();

    enum Phase { idle, loading, loaded, declined, failed }

    /** What a map request should do next. */
    enum Step { showMap, offerAndWait, keepWaiting, showList }

    /** How a pack status changed the connection. */
    enum Change { none, loaded, declined, failed }

    Step request(UUID player, long now) {
        State state = states.computeIfAbsent(player, ignored -> new State());
        return switch (state.phase) {
            case loaded -> Step.showMap;
            case declined -> Step.showList;
            case loading -> hasWaitedForRetry(state, now) ? offer(state, now) : Step.keepWaiting;
            case failed -> hasWaitedForRetry(state, now) ? offer(state, now) : Step.showList;
            case idle -> offer(state, now);
        };
    }

    /** Statuses for connections that were never offered the pack are ignored. */
    Change status(UUID player, Status status) {
        State state = states.get(player);
        if (state == null || state.phase == Phase.idle) return Change.none;
        return switch (status) {
            case ACCEPTED, DOWNLOADED -> Change.none;
            case SUCCESSFULLY_LOADED -> change(state, Phase.loaded, Change.loaded);
            case DECLINED -> change(state, Phase.declined, Change.declined);
            case FAILED_DOWNLOAD, INVALID_URL, DISCARDED, FAILED_RELOAD -> change(state, Phase.failed, Change.failed);
        };
    }

    /** True while the illustrated map is, or soon will be, available to this player. */
    boolean canShowMap(UUID player) {
        Phase phase = phase(player);
        return phase == Phase.loaded || phase == Phase.loading;
    }

    Phase phase(UUID player) {
        State state = states.get(player);
        return state == null ? Phase.idle : state.phase;
    }

    void forget(UUID player) { states.remove(player); }
    void clear() { states.clear(); }

    private static Step offer(State state, long now) {
        state.phase = Phase.loading;
        state.offeredAt = now;
        return Step.offerAndWait;
    }

    private static Change change(State state, Phase phase, Change change) {
        state.phase = phase;
        return change;
    }

    private static boolean hasWaitedForRetry(State state, long now) {
        return now - state.offeredAt >= retryInterval.toNanos();
    }

    private static final class State {
        private Phase phase = Phase.idle;
        private long offeredAt;
    }
}
