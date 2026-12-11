package org.thehill.hill175.minigames.plugins;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

/** Parkour is solo: every player starts alone, at once. The course is built once the server has finished starting. */
public final class ParkourLauncher implements GameLauncher {
    private final ParkourGame game;

    public ParkourLauncher(JavaPlugin hill, World campus, Location hubSpawn) {
        game = new ParkourGame(hill, campus, hubSpawn);
        hill.getServer().getScheduler().runTask(hill, () -> prepare(hill));
    }

    private void prepare(JavaPlugin hill) {
        try {
            game.prepare();
        } catch (RuntimeException | LinkageError failure) {
            hill.getLogger().log(Level.SEVERE, "Could not prepare Parkour.", failure);
        }
    }

    @Override
    public boolean available() {
        return game.available();
    }

    @Override
    public int playing() {
        return game.playing();
    }

    @Override
    public boolean playing(Player player) {
        return game.playing(player);
    }

    @Override
    public JoinResult join(Player player) {
        return game.start(player);
    }

    @Override
    public void leave(Player player) {
        game.leave(player);
    }

    @Override
    public void close() {
        game.close();
    }
}
