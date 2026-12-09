package org.thehill.hill175.minigames.hub;

import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.thehill.hill175.competition.CompetitionModule;
import org.thehill.hill175.minigames.transport.HubTransport;
import org.thehill.hill175.ui.BedrockForms;
import org.thehill.hill175.ui.IconMenu;
import org.thehill.hill175.world.WorldModule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

public final class HubMinigames implements Listener, AutoCloseable {
    private static final int COUNTDOWN_SECONDS = 10;
    private static final String OFFLINE = "Minigames are offline. Please try again later.";
    private static final String STAY = "Use Exit Queue before leaving the hub.";

    private final JavaPlugin plugin;
    private final CompetitionModule competition;
    private final WorldModule worlds;
    private final HubTransport transport;
    private final QueueInventory inventory;
    private final MatchQueues queues = new MatchQueues();
    private final Map<UUID, Player> players = new HashMap<>();
    private final BedrockForms forms;
    private final IconMenu menus;
    private final BukkitTask timer;
    private Minigame counting;
    private int remaining;
    private boolean arenaFree;

    public HubMinigames(JavaPlugin plugin, CompetitionModule competition, WorldModule worlds, boolean configured) {
        this.plugin = plugin;
        this.competition = competition;
        this.worlds = worlds;
        inventory = new QueueInventory(plugin);
        transport = configured ? new HubTransport(plugin) : null;
        forms = configured ? new BedrockForms(plugin) : null;
        menus = configured ? new IconMenu(plugin, forms, this::eligible, competition::participantKey) : null;
        timer = configured ? Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L) : null;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public boolean holding(Player player) {
        return queues.contains(player.getUniqueId()) || transport != null && transport.transferring(player);
    }

    public void restoreAfterSignIn(Player player) {
        try {
            inventory.restoreAfterSignIn(player);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not restore the hub inventory for " + player.getUniqueId(), exception);
        }
    }

    public void open(Player player) {
        if (menus == null || !eligible(player)) return;
        Minigame current = queues.game(player.getUniqueId());
        var menu = menus.screen("Minigames");
        if (current != null) {
            menu.header(new IconMenu.Icon(current.icon, current.title, status(current), null));
            menu.add(new IconMenu.Icon(Material.BARRIER, "Exit Queue", "Leave this minigame queue.",
                    () -> leave(player, "You left the " + current.title + " queue."))
                    .withClick("Click to leave!").withColor(NamedTextColor.RED));
        } else if (transport.transferring(player)) {
            tell(player, "Connecting to your minigame.", NamedTextColor.YELLOW);
            return;
        } else {
            boolean online = transport.online();
            if (!online) menu.header(new IconMenu.Icon(Material.REDSTONE, "Minigames Offline",
                    "Please try again later.", null).withColor(NamedTextColor.RED));
            for (Minigame game : Minigame.values()) {
                String description = game.description + (online ? "\n" + status(game) : "");
                menu.add(new IconMenu.Icon(game.icon, game.title, description, online ? () -> join(player, game) : null)
                        .withClick(online ? "Click to join!" : null));
            }
        }
        menu.show(player);
    }

    private boolean eligible(Player player) {
        return player.isOnline() && !player.isDead() && competition.isAuthenticated(player)
                && !competition.isCameraPreviewing(player) && player.getWorld().equals(worlds.hubWorld());
    }

    private String status(Minigame game) {
        return queues.size(game) + " / " + MatchQueues.CAPACITY + " queued"
                + (counting == game ? ". Starts in " + remaining + "s." : ".");
    }

    private void join(Player player, Minigame game) {
        if (!eligible(player)) return;
        if (holding(player)) {
            tell(player, "You are already queued or connecting to a minigame.", NamedTextColor.YELLOW);
            return;
        }
        if (!transport.online()) {
            tell(player, OFFLINE, NamedTextColor.RED);
            return;
        }
        UUID playerId = player.getUniqueId();
        if (queues.size(game) >= MatchQueues.CAPACITY) {
            tell(player, "The " + game.title + " queue is full.", NamedTextColor.RED);
            return;
        }
        try {
            inventory.recover(player);
            inventory.equip(player);
        } catch (RuntimeException exception) {
            recover(player);
            plugin.getLogger().log(Level.WARNING, "Could not equip a minigame queue control.", exception);
            tell(player, "Your minigame queue could not be opened. Please try again later.", NamedTextColor.RED);
            return;
        }
        if (!queues.join(game, playerId)) {
            recover(player);
            return;
        }
        players.put(playerId, player);
        competition.cancelHubTravel(player);
        tell(player, "You joined the " + game.title + " queue. Use Exit Queue to leave.", NamedTextColor.GREEN);
        updateStatus();
    }

    private void leave(Player player, String message) {
        if (!remove(player)) return;
        recover(player);
        if (!player.isOnline() || message == null) return;
        tell(player, message, NamedTextColor.YELLOW);
        player.sendActionBar(Component.empty());
    }

    private boolean remove(Player player) {
        UUID playerId = player.getUniqueId();
        if (!players.remove(playerId, player)) return false;
        Minigame game = queues.game(playerId);
        queues.leave(playerId);
        if (game == counting && queues.size(game) < MatchQueues.MINIMUM) counting = null;
        return true;
    }

    private boolean recover(Player player) {
        try {
            if (inventory.recover(player)) player.saveData();
            return true;
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not restore the queue inventory for " + player.getUniqueId(), exception);
            return false;
        }
    }

    private void tick() {
        for (UUID id : queues.players()) {
            Player player = players.get(id);
            if (!eligible(player)) leave(player, null);
        }
        if (queues.players().isEmpty()) {
            counting = null;
            return;
        }
        if (!transport.online()) {
            for (Player player : List.copyOf(players.values())) leave(player, OFFLINE);
            counting = null;
            return;
        }
        arenaFree = transport.available();
        Minigame next = arenaFree ? queues.next() : null;
        if (next != counting) {
            counting = next;
            remaining = COUNTDOWN_SECONDS;
        } else if (counting != null && --remaining == 0) {
            dispatch(counting);
        }
        updateStatus();
    }

    private void dispatch(Minigame game) {
        List<Player> roster = queues.roster(game).stream().map(players::get).toList();
        counting = null;
        boolean restored = true;
        for (Player player : roster) restored &= recover(player);
        boolean accepted = false;
        if (restored) {
            try {
                accepted = transport.dispatch(game.id, roster);
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Minigame dispatch failed.", exception);
            }
        }
        if (accepted) {
            for (Player player : roster) {
                queues.leave(player.getUniqueId());
                players.remove(player.getUniqueId());
                tell(player, "Connecting to " + game.title + ".", NamedTextColor.GREEN);
            }
            return;
        }
        queues.defer(game);
        for (Player player : roster) {
            if (transport.transferring(player)) {
                queues.leave(player.getUniqueId());
                players.remove(player.getUniqueId());
                continue;
            }
            try {
                inventory.equip(player);
                tell(player, "The match could not start. Your queue place is saved.", NamedTextColor.YELLOW);
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not reissue a minigame queue control.", exception);
                leave(player, "Your queue place was released. Please try joining again.");
            }
        }
    }

    private void updateStatus() {
        for (Minigame game : Minigame.values()) {
            if (queues.size(game) == 0) continue;
            String detail = "";
            if (queues.size(game) < MatchQueues.MINIMUM) detail = " Waiting for at least two players.";
            else if (counting != game) {
                detail = arenaFree ? " Waiting for an earlier queue." : " Waiting for the arena.";
            }
            Component status = Component.text(game.title + "  " + status(game) + detail, NamedTextColor.AQUA);
            for (UUID id : queues.roster(game)) players.get(id).sendActionBar(status);
        }
    }

    private static void tell(Player player, String message, NamedTextColor color) {
        player.sendMessage(Component.text(message, color));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        try {
            if (inventory.recover(player)) inventory.saveForReconnect(player);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not recover the queue inventory for " + player.getUniqueId(), exception);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (forms != null) forms.clear(player);
        releaseForReconnect(player);
    }

    private void releaseForReconnect(Player player) {
        boolean queued = remove(player);
        if (!queued && (transport == null || !transport.transferring(player))) return;
        try {
            if (queued) inventory.recover(player);
            inventory.saveForReconnect(player);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save the queue inventory for " + player.getUniqueId(), exception);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        if (!player.getWorld().equals(worlds.hubWorld())) {
            if (forms != null) forms.clear(player);
            leave(player, null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (!holding(event.getPlayer()) || event.getTo() == null) return;
        if (event.getTo().getWorld().equals(worlds.authenticationSpawn().getWorld())) return;
        event.setCancelled(true);
        tell(event.getPlayer(), STAY, NamedTextColor.YELLOW);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPortal(PlayerPortalEvent event) { onTeleport(event); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectate(PlayerStartSpectatingEntityEvent event) {
        if (holding(event.getPlayer())) {
            event.setCancelled(true);
            tell(event.getPlayer(), STAY, NamedTextColor.YELLOW);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        if (holding(event.getPlayer())) event.setRespawnLocation(worlds.hubSpawn());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (!holding(player)) return;
        event.setKeepInventory(true);
        event.getDrops().clear();
        leave(player, "You left the minigame queue.");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onUse(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!holding(player)) return;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.HAND && inventory.isExit(event.getItem())) {
            leave(player, "You left the minigame queue.");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !holding(player)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() == player.getInventory() && inventory.isExit(event.getCurrentItem())) {
            plugin.getServer().getScheduler().runTask(plugin, () -> leave(player, "You left the minigame queue."));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && holding(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent event) {
        if (holding(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        if (holding(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && holding(player)) event.setCancelled(true);
    }

    @Override
    public void close() {
        if (timer != null) timer.cancel();
        if (plugin.getServer().isStopping()) {
            for (Player player : plugin.getServer().getOnlinePlayers()) releaseForReconnect(player);
        }
        for (Player player : List.copyOf(players.values())) leave(player, null);
        if (menus != null) menus.close();
        if (forms != null) forms.close();
        if (transport != null) transport.close();
    }
}
