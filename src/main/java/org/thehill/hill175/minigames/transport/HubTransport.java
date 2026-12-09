package org.thehill.hill175.minigames.transport;

import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class HubTransport {
    private final JavaPlugin plugin;
    private final MatchMailbox mailbox;
    private final Transfers transfers;
    private final SecureRandom random = new SecureRandom();
    private final Map<UUID, Player> inTransit = new HashMap<>();

    public HubTransport(JavaPlugin plugin) {
        this.plugin = plugin;
        mailbox = MatchMailbox.configured();
        transfers = new Transfers(plugin, false);
    }

    public boolean online() {
        try {
            return mailbox.liveBackend(System.currentTimeMillis()) != null;
        } catch (IOException | IllegalArgumentException unavailable) {
            return false;
        }
    }

    public boolean available() {
        return online() && !mailbox.occupied();
    }

    public boolean transferring(Player player) {
        return inTransit.get(player.getUniqueId()) == player;
    }

    public boolean dispatch(String game, List<Player> players) {
        var roster = new ArrayList<MatchRoster.Member>();
        try {
            long now = System.currentTimeMillis();
            UUID backend = mailbox.liveBackend(now);
            if (backend == null || mailbox.occupied()) return false;
            for (Player player : players) {
                if (!player.isOnline() || transferring(player)) return false;
                String xuid = transfers.xuid(player.getUniqueId());
                byte[] ticket = new byte[32];
                if (xuid == null) {
                    random.nextBytes(ticket);
                    player.storeCookie(Transfers.COOKIE, ticket);
                }
                roster.add(new MatchRoster.Member(player.getUniqueId(), player.getName(),
                        xuid == null ? "" : xuid, xuid == null ? Base64.getEncoder().encodeToString(ticket) : ""));
            }
            if (!mailbox.publish(new MatchRoster(backend, game, now + MatchRoster.ARRIVAL_MILLIS, roster))) return false;
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().warning("Could not reserve a minigame: " + error.getClass().getSimpleName());
            return false;
        }
        // Publication owns the match even if one client disconnects during the following transfers.
        for (int i = 0; i < players.size(); i++) {
            Player player = players.get(i);
            try {
                inTransit.put(player.getUniqueId(), player);
                transfers.send(player, !roster.get(i).xuid().isEmpty());
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    if (inTransit.remove(player.getUniqueId(), player) && player.isOnline()) {
                        player.sendMessage("The transfer timed out. Choose a game at the Minigames guide to try again.");
                    }
                }, 300L);
            } catch (RuntimeException error) {
                inTransit.remove(player.getUniqueId(), player);
                player.sendMessage("The transfer failed. Your hub inventory has been restored.");
                plugin.getLogger().warning("Could not send a minigame transfer: " + error.getClass().getSimpleName());
            }
        }
        return true;
    }

    public void close() {
        inTransit.clear();
    }
}
