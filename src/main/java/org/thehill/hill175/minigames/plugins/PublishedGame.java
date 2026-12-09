package org.thehill.hill175.minigames.plugins;

import java.util.List;
import java.util.function.Consumer;
import org.bukkit.entity.Player;

public interface PublishedGame {
    void prepare();
    void start(String gameId, List<Player> players, Consumer<Player> finished);
    void leave(Player player);
    default void close() {}
}
