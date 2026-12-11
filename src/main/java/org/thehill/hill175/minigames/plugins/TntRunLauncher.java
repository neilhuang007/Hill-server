package org.thehill.hill175.minigames.plugins;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import tntrun.TNTRun;
import tntrun.arena.Arena;
import tntrun.datahandler.ArenasManager;
import tntrun.lobby.GlobalLobby;

import java.util.List;
import java.util.Optional;

/** TNT Run and TNT Jump are both TNTRun_reloaded arenas; the arena names tell them apart. */
public final class TntRunLauncher extends ArenaLauncher {
    public TntRunLauncher(List<String> arenas) {
        this("TNT Run", arenas);
    }

    public TntRunLauncher(String title, List<String> arenas) {
        super(title, "tntrun", arenas);
        manager();
    }

    private static ArenasManager manager() {
        TNTRun plugin = TNTRun.getInstance();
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
        GlobalLobby lobby = TNTRun.getInstance().getGlobalLobby();
        if (lobby.isLobbyLocationSet() && HubPoint.same(lobby.getLobbyLocation(), hub)) return;
        lobby.setLobbyLocation(hub.clone());
        lobby.saveToConfig();
    }
}
