package org.thehill.hill175.minigames.hub;

import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

final class MatchQueues {
    static final int MINIMUM = 2;
    static final int CAPACITY = 8;

    private final Map<Minigame, LinkedHashSet<UUID>> queues = new EnumMap<>(Minigame.class);
    private final LinkedHashSet<Minigame> ready = new LinkedHashSet<>();

    MatchQueues() {
        for (Minigame game : Minigame.values()) queues.put(game, new LinkedHashSet<>());
    }

    boolean join(Minigame game, UUID player) {
        if (contains(player) || size(game) == CAPACITY) return false;
        queues.get(game).add(player);
        if (size(game) >= MINIMUM) ready.add(game);
        return true;
    }

    void leave(UUID player) {
        queues.forEach((game, members) -> {
            if (members.remove(player) && members.size() < MINIMUM) ready.remove(game);
        });
    }

    Minigame game(UUID player) {
        for (Minigame game : Minigame.values()) {
            if (queues.get(game).contains(player)) return game;
        }
        return null;
    }

    boolean contains(UUID player) { return game(player) != null; }

    int size(Minigame game) { return queues.get(game).size(); }

    List<UUID> roster(Minigame game) { return List.copyOf(queues.get(game)); }

    List<UUID> players() { return queues.values().stream().flatMap(LinkedHashSet::stream).toList(); }

    Minigame next(Predicate<Minigame> available) {
        return ready.stream().filter(available).findFirst().orElse(null);
    }
}
