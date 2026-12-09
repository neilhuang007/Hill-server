package org.thehill.hill175.minigames.transport;

import com.destroystokyo.paper.event.profile.ProfileWhitelistVerifyEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.minigames.arena.ArenaEngine;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class MinigameServerPlugin extends JavaPlugin implements Listener {
    private static final Component GUIDE = Component.text("Join a queue at the Minigames guide in the Hill hub.");
    private final UUID boot = UUID.randomUUID();
    private final Set<Player> guests = new LinkedHashSet<>();
    private volatile Arrivals arrivals;
    private ArenaEngine arena;
    private MatchMailbox mailbox;
    private Transfers transfers;
    private volatile boolean serving;
    private long nextHeartbeat;

    @Override
    public void onEnable() {
        try {
            if (!getServer().hasWhitelist() || !getServer().getOperators().isEmpty()
                    || !getServer().getWhitelistedPlayers().isEmpty()) {
                throw new IllegalStateException("The minigame server requires an empty enabled whitelist and no operators");
            }
            mailbox = MatchMailbox.configured();
            transfers = new Transfers(this, true);
            arena = new ArenaEngine(this);
            getServer().getPluginManager().registerEvents(this, this);
            for (String name : List.of("leave", "hub")) {
                Objects.requireNonNull(getCommand(name)).setExecutor((sender, command, label, args) -> {
                    if (sender instanceof Player player) {
                        guests.remove(player);
                        if (arena.playing()) arena.leave(player);
                        returnToHub(player);
                    }
                    return true;
                });
            }
            getServer().getScheduler().runTask(this, this::prepare);
        } catch (RuntimeException error) {
            stopSafely(error);
        }
    }

    private void prepare() {
        try {
            arena.prepare();
            mailbox.begin(boot);
            serving = true;
            getServer().getScheduler().runTaskTimer(this, this::tick, 1L, 5L);
            getLogger().info("Minigame admission ready");
        } catch (IOException | RuntimeException error) {
            stopSafely(error);
        }
    }

    private void stopSafely(Exception error) {
        getLogger().log(Level.SEVERE, "Stopping the minigame server because admission could not continue.", error);
        getServer().shutdown();
    }

    private synchronized Arrivals current() throws IOException {
        if (arrivals == null) {
            MatchRoster roster = mailbox.read();
            if (roster == null) return null;
            if (!roster.backend().equals(boot)) {
                mailbox.clearMatch();
                return null;
            }
            arrivals = new Arrivals(roster);
        }
        return arrivals;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        if (!serving) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, GUIDE);
            return;
        }
        try {
            Arrivals window = current();
            var member = window == null ? null : window.candidate(event.getName(), System.currentTimeMillis());
            if (member != null) {
                String xuid = transfers.xuid(event.getUniqueId());
                byte[] cookie = member.xuid().isEmpty() && xuid == null && event.isTransferred()
                        ? event.getConnection().retrieveCookie(Transfers.COOKIE).get(5, TimeUnit.SECONDS) : null;
                if (window.prove(member, event.getUniqueId(), xuid, getServer().getOnlineMode(), event.isTransferred(),
                        cookie, System.currentTimeMillis())) {
                    // Password protected offline profiles can have a reserved hub UUID.
                    if (!member.id().equals(event.getUniqueId())) {
                        event.setPlayerProfile(getServer().createProfileExact(member.id(), member.name()));
                    }
                    return;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            getLogger().warning("Minigame admission failed: " + error.getClass().getSimpleName());
        }
        event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, GUIDE);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void whitelist(ProfileWhitelistVerifyEvent event) {
        Arrivals window = arrivals;
        event.setWhitelisted(window != null && window.proved(event.getPlayerProfile().getId()));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) {
        event.joinMessage(null);
        Player player = event.getPlayer();
        Arrivals window = arrivals;
        if (window == null || !window.join(player.getUniqueId(), System.currentTimeMillis())) {
            player.kick(GUIDE);
            return;
        }
        guests.add(player);
        player.setGameMode(GameMode.SPECTATOR);
        player.sendMessage("Waiting for the other players. Use /hub to leave.");
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        event.quitMessage(null);
        guests.remove(event.getPlayer());
    }

    @EventHandler
    public void commandList(PlayerCommandSendEvent event) {
        event.getCommands().retainAll(Set.of("hub", "leave"));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void command(PlayerCommandPreprocessEvent event) {
        if (!Set.of("/hub", "/leave").contains(event.getMessage().trim().toLowerCase(Locale.ROOT))) {
            event.setCancelled(true);
            event.getPlayer().sendMessage("Use /hub to leave the game.");
        }
    }

    // Player chat and its associated school moderation controls live on the hub.
    @EventHandler(priority = EventPriority.LOWEST)
    public void chat(AsyncChatEvent event) {
        event.setCancelled(true);
        event.getPlayer().sendMessage("Player chat is available in the hub.");
    }

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            if (now >= nextHeartbeat) {
                mailbox.pulse(now);
                nextHeartbeat = now + 1000;
            }
            Arrivals window = current();
            if (window == null || !window.ready(now)) return;
            window.seal();
            var players = guests.stream().filter(Player::isOnline).toList();
            if (players.size() >= 2) {
                try {
                    arena.start(window.roster.game(), players, this::finish);
                } catch (RuntimeException error) {
                    getLogger().log(Level.SEVERE, "The arena could not start.", error);
                    // A partial arena must be cleared before another match uses this backend.
                    finish();
                    getServer().shutdown();
                }
            } else {
                players.forEach(player -> player.sendMessage("Too few players arrived to start the match."));
                finish();
            }
        } catch (IOException | RuntimeException error) {
            stopSafely(error);
        }
    }

    private void returnToHub(Player player) {
        if (!player.isOnline()) return;
        Component reconnect = Component.text("Reconnect to the Hill hub to continue playing.");
        try {
            player.setGameMode(GameMode.SPECTATOR);
            transfers.send(player, transfers.xuid(player.getUniqueId()) != null);
            getServer().getScheduler().runTaskLater(this, () -> {
                if (player.isOnline()) player.kick(reconnect);
            }, 200L);
        } catch (RuntimeException error) {
            player.kick(reconnect);
        }
    }

    private synchronized void finish() {
        List<Player> returning = List.copyOf(guests);
        guests.clear();
        returning.forEach(this::returnToHub);
        try {
            mailbox.clearMatch();
            arrivals = null;
        } catch (IOException error) {
            stopSafely(error);
        }
    }

    @Override
    public void onDisable() {
        if (serving) {
            serving = false;
            try {
                mailbox.stop();
            } catch (IOException error) {
                getLogger().warning("Could not clear the minigame heartbeat.");
            }
        }
        if (arena != null) arena.close();
        if (!getServer().isStopping()) getServer().shutdown();
    }
}
