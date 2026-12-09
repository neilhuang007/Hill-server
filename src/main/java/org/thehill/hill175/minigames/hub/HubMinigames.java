package org.thehill.hill175.minigames.hub;

import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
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
import org.thehill.hill175.minigames.plugins.PublishedArenas;
import org.thehill.hill175.ui.BedrockForms;
import org.thehill.hill175.ui.IconMenu;
import org.thehill.hill175.world.WorldModule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.logging.Level;

public final class HubMinigames implements Listener, AutoCloseable {
    private static final int COUNTDOWN_SECONDS = 10;
    private static final Set<String> GAME_PLUGINS = Set.of("MinigamesCore", "BlockParty", "JumpPad", "Parkour");
    private static final String OFFLINE = "Minigames are offline. Please try again later.";
    private static final String STAY = "Use Exit Queue before leaving the hub.";

    private final JavaPlugin plugin;
    private final CompetitionModule competition;
    private final WorldModule worlds;
    private final PublishedArenas arena;
    private final Map<UUID, Player> participants = new HashMap<>();
    private boolean ready;
    private final QueueInventory inventory;
    private final MatchQueues queues = new MatchQueues();
    private final Map<UUID, Player> players = new HashMap<>();
    private final BedrockForms forms;
    private final IconMenu menus;
    private final BukkitTask timer;
    private Minigame counting;
    private int remaining;

    public HubMinigames(JavaPlugin plugin, CompetitionModule competition, WorldModule worlds, boolean configured) {
        this.plugin = plugin;
        this.competition = competition;
        this.worlds = worlds;
        inventory = new QueueInventory(plugin);
        arena = configured ? new PublishedArenas(plugin, worlds.hubSpawn()) : null;
        if (arena != null) Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                arena.prepare();
                ready = true;
            } catch (RuntimeException failure) {
                plugin.getLogger().log(Level.SEVERE, "Could not prepare the minigame arena.", failure);
            }
        });
        forms = configured ? new BedrockForms(plugin) : null;
        menus = configured ? new IconMenu(plugin, forms, this::eligible, competition::participantKey) : null;
        timer = configured ? Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L) : null;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public boolean holding(Player player) {
        return queues.contains(player.getUniqueId());
    }

    public boolean blocksTravel(Player player) {
        return holding(player) || participants.containsKey(player.getUniqueId());
    }

    public boolean ownsWorld(World world) {
        return arena != null && arena.ownsWorld(world);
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
        } else {
            boolean online = ready;
            if (!online) menu.header(new IconMenu.Icon(Material.REDSTONE, "Minigames Offline",
                    "Please try again later.", null).withColor(NamedTextColor.RED));
            for (Minigame game : Minigame.values()) {
                boolean available = online && arena.supports(game.id);
                String description = game.description + (available ? "\n" + status(game) : "\nCurrently unavailable.");
                menu.add(new IconMenu.Icon(game.icon, game.title, description, available ? () -> join(player, game) : null)
                        .withClick(available ? "Click to join!" : null));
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
            tell(player, "You are already in a minigame queue.", NamedTextColor.YELLOW);
            return;
        }
        if (!ready || !arena.supports(game.id)) {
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
        if (!ready) {
            for (Player player : List.copyOf(players.values())) leave(player, OFFLINE);
            counting = null;
            return;
        }
        Minigame next = queues.next(game -> !arena.busy(game.id));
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
        for (Player player : roster) {
            remove(player);
            participants.put(player.getUniqueId(), player);
            tell(player, "Joining " + game.title + ". Use /leave to return to the hub.", NamedTextColor.GREEN);
        }
        try {
            for (Player player : roster) player.getInventory().clear();
            arena.start(game.id, roster, this::returnToHub);
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not start " + game.title, failure);
            for (Player player : roster) {
                tell(player, "The match could not start. Returning to the hub.", NamedTextColor.YELLOW);
                returnToHub(player);
            }
        }
    }

    public void leaveGame(Player player) {
        if (participants.containsKey(player.getUniqueId())) {
            // Native finish handlers may still be restoring their inventory. Their callback owns the final hub return.
            if (!arena.requestLeave(player)) returnToHub(player);
        } else if (holding(player)) leave(player, "You left the minigame queue.");
        else tell(player, "You are not in a minigame or queue.", NamedTextColor.YELLOW);
    }

    private void returnToHub(Player player) {
        if (!participants.remove(player.getUniqueId(), player)) return;
        arena.detach(player);
        if (!player.isOnline()) {
            saveForReconnect(player);
            return;
        }
        competition.teleportHub(player);
        if (ownsWorld(player.getWorld())) {
            participants.put(player.getUniqueId(), player);
            tell(player, "Your return was interrupted. Use /hub to try again.", NamedTextColor.YELLOW);
        } else {
            recover(player);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMatchCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        String command = event.getMessage().strip();
        if (command.length() < 2) return;
        var target = Bukkit.getPluginCommand(command.substring(1).split(" ", 2)[0]);
        if (target != null && GAME_PLUGINS.contains(target.getPlugin().getName())) {
            event.setCancelled(true);
            tell(player, "Use the Minigames guide in the hub to join, or /leave to exit.", NamedTextColor.YELLOW);
            return;
        }
        if (!participants.containsKey(player.getUniqueId())) return;
        if (command.equalsIgnoreCase("/leave") || command.equalsIgnoreCase("/hub") || command.equalsIgnoreCase("/lobby")) {
            event.setCancelled(true);
            leaveGame(player);
        } else if (!command.equalsIgnoreCase("/help") && !command.equalsIgnoreCase("/rules")) {
            event.setCancelled(true);
            tell(player, "Use /leave to return to the hub before using this command.", NamedTextColor.YELLOW);
        }
    }

    private void updateStatus() {
        for (Minigame game : Minigame.values()) {
            if (queues.size(game) == 0) continue;
            String detail = "";
            if (queues.size(game) < MatchQueues.MINIMUM) detail = " Waiting for at least two players.";
            else if (counting != game) {
                detail = arena.busy(game.id) ? " Waiting for this game to finish." : " Waiting to start.";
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
        boolean active = participants.remove(player.getUniqueId(), player);
        if (!remove(player) && !active) return;
        if (active) arena.detach(player);
        saveForReconnect(player);
    }

    private void saveForReconnect(Player player) {
        try {
            inventory.recover(player);
            inventory.saveForReconnect(player);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save the queue inventory for " + player.getUniqueId(), exception);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        if (player.getWorld().equals(worlds.authenticationSpawn().getWorld())) {
            releaseForReconnect(player);
        }
        if (!player.getWorld().equals(worlds.hubWorld())) {
            if (forms != null) forms.clear(player);
            leave(player, null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null) return;
        Player player = event.getPlayer();
        World destination = event.getTo().getWorld();
        boolean active = participants.containsKey(player.getUniqueId());
        if (ownsWorld(destination)) {
            if (!active || !competition.isAuthenticated(player)) event.setCancelled(true);
            return;
        }
        if (!active && !holding(player) || destination.equals(worlds.authenticationSpawn().getWorld())) return;
        if (active && destination.equals(worlds.hubWorld())
                && event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN) return;
        event.setCancelled(true);
        tell(player, active ? "Use /leave to return to the hub." : STAY, NamedTextColor.YELLOW);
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
        for (Player player : List.copyOf(participants.values())) returnToHub(player);
        if (arena != null) arena.close();
    }
}
