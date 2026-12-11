package org.thehill.hill175.minigames.plugins;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import spleef.Spleef;
import spleef.arena.Arena;
import spleef.datahandler.ArenasManager;
import spleef.lobby.GlobalLobby;

import java.util.List;
import java.util.Optional;

public final class SpleefLauncher extends ArenaLauncher {
    public SpleefLauncher(List<String> arenas) {
        super("Spleef", "spleef", arenas);
        manager();
    }

    private static ArenasManager manager() {
        Spleef plugin = Spleef.getInstance();
        return plugin == null ? null : plugin.amanager;
    }

    @Override
    Optional<ArenaState> state(String arenaName) {
        ArenasManager manager = manager();
        Arena arena = manager == null ? null : manager.getArenaByName(arenaName);
        if (arena == null) return Optional.empty();
        var status = arena.getStatusManager();
        return Optional.of(new ArenaState(arena.getArenaName(), status.isArenaEnabled(), status.isArenaStarting(),
                status.isArenaRunning(), status.isArenaRegenerating(), arena.getPlayersManager().getPlayersCount(),
                arena.getStructureManager().getMaxPlayers(), arena.getStructureManager().getMinPlayers()));
    }

    @Override
    Optional<String> arenaOf(Player player) {
        ArenasManager manager = manager();
        Arena arena = manager == null ? null : manager.getPlayerArena(player.getName());
        return Optional.ofNullable(arena).map(Arena::getArenaName);
    }

    @Override
    public void returnTo(Location hub) {
        GlobalLobby lobby = Spleef.getInstance().getGlobalLobby();
        if (lobby.isLobbyLocationSet() && HubPoint.same(lobby.getLobbyLocation(), hub)) return;
        lobby.setLobbyLocation(hub.clone());
        lobby.saveToConfig();
    }
}
