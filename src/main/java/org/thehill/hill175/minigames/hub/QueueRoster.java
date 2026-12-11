package org.thehill.hill175.minigames.hub;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Who is waiting for which game, oldest first. A player waits in at most one queue. */
final class QueueRoster {
    private final Map<UUID, Minigame> queued = new LinkedHashMap<>();

    Optional<Minigame> gameOf(UUID playerId) {
        return Optional.ofNullable(queued.get(playerId));
    }

    /** Puts the player at the back of the game's queue, moving them out of any other queue. */
    void add(UUID playerId, Minigame game) {
        queued.remove(playerId);
        queued.put(playerId, game);
    }

    boolean remove(UUID playerId) {
        return queued.remove(playerId) != null;
    }

    List<UUID> members(Minigame game) {
        return queued.entrySet().stream().filter(entry -> entry.getValue() == game).map(Map.Entry::getKey).toList();
    }

    int size(Minigame game) {
        return (int) queued.values().stream().filter(queuedGame -> queuedGame == game).count();
    }

    List<Minigame> games() {
        return queued.values().stream().distinct().toList();
    }

    void clear() {
        queued.clear();
    }
}
