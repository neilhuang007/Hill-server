package org.thehill.hill175.minigames.hub;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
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
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.thehill.hill175.blueprint.CampusGameCopy;
import org.thehill.hill175.competition.CompetitionModule;
import org.thehill.hill175.minigames.leaderboard.GrandPrixRecords;
import org.thehill.hill175.minigames.leaderboard.HubLeaderboards;
import org.thehill.hill175.minigames.plugins.BlockPartyLauncher;
import org.thehill.hill175.minigames.plugins.BoatRaceLauncher;
import org.thehill.hill175.minigames.plugins.GameLauncher;
import org.thehill.hill175.minigames.plugins.JumpPadAccess;
import org.thehill.hill175.minigames.plugins.MinigameWorlds;
import org.thehill.hill175.minigames.plugins.ParkourGame;
import org.thehill.hill175.minigames.plugins.ParkourLauncher;
import org.thehill.hill175.minigames.plugins.SpleefLauncher;
import org.thehill.hill175.minigames.plugins.TntJumpPads;
import org.thehill.hill175.minigames.plugins.TntRunLauncher;
import org.thehill.hill175.ui.BedrockForms;
import org.thehill.hill175.ui.IconMenu;
import org.thehill.hill175.ui.InstructionText;
import org.thehill.hill175.world.WorldModule;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.Stream;

/**
 * The Minigames guide. Clicking a game joins an arena that is already counting down, or waits in the hub queue until a
 * round can form; the published plugin owns the rounds and finish. Parkour is solo and starts at once. Hill restores
 * the hub kit when the player comes back and offers Play Again.
 */
public final class HubMinigames implements Listener, AutoCloseable {
    private static final Set<String> GAME_PLUGINS = Set.of("TNTRun_reloaded", "Spleef_reloaded", "BlockParty", "Parkour");
    private static final Set<String> LEAVE_COMMANDS = Set.of("leave", "hub", "lobby");
    private static final Set<String> COMMANDS_IN_GAME = Set.of("help", "rules");
    private static final String HUB_ONLY = "Use the Minigames guide in the hub to play.";
    private static final String LEAVE_FIRST = "Use /leave to return to the hub before using this command.";
    private static final long LOBBY_DELAY_TICKS = 40L;
    private static final long LEAVE_GRACE_TICKS = 10L;
    private static final long RESTORE_DELAY_TICKS = 2L;
    private static final String GRAND_PRIX_RECORDS_FILE = "grand-prix-records.tsv";
    private static final Set<InventoryAction> ITEM_DROPS = Set.of(InventoryAction.DROP_ALL_SLOT, InventoryAction.DROP_ONE_SLOT,
            InventoryAction.DROP_ALL_CURSOR, InventoryAction.DROP_ONE_CURSOR, InventoryAction.CLONE_STACK);

    private final JavaPlugin plugin;
    private final CompetitionModule competition;
    private final WorldModule worlds;
    private final MinigameWorlds mapWorlds;
    private final Map<Minigame, GameLauncher> launchers = new EnumMap<>(Minigame.class);
    private record Session(Minigame game) { }

    private final Map<UUID, Session> active = new HashMap<>();
    private final Set<UUID> returning = new HashSet<>();
    private final PlayAgainOffer playAgain;
    private final MinigameQueue queue;
    private final BedrockForms forms;
    private final IconMenu menus;
    private final JumpPadAccess jumpPads;
    private final TntJumpPads launchPads;
    private final BukkitTask lobbyTask;
    private final GrandPrixRecords records;
    private final BukkitTask leaderboardTask;
    private HubLeaderboards leaderboards;

    public HubMinigames(JavaPlugin plugin, CompetitionModule competition, WorldModule worlds, boolean configured) {
        this.plugin = plugin;
        this.competition = competition;
        this.worlds = worlds;
        playAgain = new PlayAgainOffer(plugin);
        mapWorlds = configured ? new MinigameWorlds(plugin, worlds) : null;
        if (mapWorlds != null) mapWorlds.load();
        forms = configured ? new BedrockForms(plugin) : null;
        menus = configured ? new IconMenu(plugin, forms, this::eligible, competition::participantKey) : null;
        records = configured ? openGrandPrixRecords() : null;
        if (configured) createLaunchers();
        queue = new MinigameQueue(plugin, launchers, this::eligible, this::send);
        launchPads = launchers.containsKey(Minigame.TNT_JUMP) ? new TntJumpPads(plugin, Minigame.TNT_JUMP.arenas(plugin.getConfig()).stream().filter(mapWorlds::arenaPrepared).toList()) : null;
        jumpPads = launchPads != null ? new JumpPadAccess(plugin, launchPads::owns) : null;
        lobbyTask = configured ? Bukkit.getScheduler().runTaskLater(plugin, this::linkLobbies, LOBBY_DELAY_TICKS) : null;
        leaderboardTask = configured ? Bukkit.getScheduler().runTask(plugin, this::startLeaderboards) : null;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Grand Prix times only compare within one track layout, so the layout version names the records' course. */
    private GrandPrixRecords openGrandPrixRecords() {
        Path file = plugin.getDataFolder().toPath().resolve("minigames").resolve(GRAND_PRIX_RECORDS_FILE);
        String course = "hill-grand-prix layout " + CampusGameCopy.GRAND_PRIX.layoutVersion();
        return new GrandPrixRecords(file, course, plugin.getLogger());
    }

    /** The boards beside the hub spawn: Parkour and the Grand Prix, each only when its game came up. */
    private void startLeaderboards() {
        boolean parkour = launchers.containsKey(Minigame.PARKOUR);
        boolean grandPrix = launchers.containsKey(Minigame.F1_BOATS);
        if (!parkour && !grandPrix) return;
        try {
            leaderboards = new HubLeaderboards(plugin, worlds.hubWorld(), worlds.hubSpawn(),
                    parkour ? ParkourGame.COURSE : null, grandPrix ? records : null);
            leaderboards.start();
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not place the hub leaderboards.", failure);
        }
    }

    private void createLaunchers() {
        for (Minigame game : Minigame.values()) {
            if (!game.plugins.stream().allMatch(Bukkit.getPluginManager()::isPluginEnabled)) continue;
            try {
                launchers.put(game, create(game));
            } catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().log(Level.WARNING, "Could not prepare " + game.title, failure);
            }
        }
    }

    private GameLauncher create(Minigame game) {
        List<String> arenas = game.arenas(plugin.getConfig()).stream().filter(mapWorlds::arenaPrepared).toList();
        return switch (game) {
            case TNT_RUN, TNT_JUMP -> new TntRunLauncher(game.title, arenas);
            case SPLEEF -> new SpleefLauncher(arenas);
            case BLOCK_PARTY -> new BlockPartyLauncher(plugin, arenas);
            case PARKOUR -> new ParkourLauncher(plugin, mapWorlds.require(MinigameWorlds.PARKOUR_WORLD), worlds.hubSpawn());
            case F1_BOATS -> new BoatRaceLauncher(plugin, mapWorlds.require(MinigameWorlds.BOAT_WORLD), worlds.hubSpawn(), records);
        };
    }

    private void linkLobbies() {
        Location hub = worlds.hubSpawn();
        for (GameLauncher launcher : launchers.values()) {
            try {
                launcher.returnTo(hub);
            } catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().log(Level.WARNING, "Could not point a minigame lobby at the hub.", failure);
            }
        }
        // The deployment scripts read these two lines to confirm every game came up.
        List<String> ready = Arrays.stream(Minigame.values())
                .filter(game -> launchers.containsKey(game) && launchers.get(game).available())
                .map(game -> game.id).toList();
        if (ready.size() == Minigame.values().length) plugin.getLogger().info("Minigame arena ready in the hub server.");
        else plugin.getLogger().warning("Available minigames: " + ready);
    }

    public boolean blocksTravel(Player player) {
        return inGame(player) && !returning.contains(player.getUniqueId());
    }

    public boolean ownsWorld(World world) {
        return mapWorlds != null && mapWorlds.owns(world);
    }

    private boolean inGame(Player player) {
        return ownsWorld(player.getWorld());
    }

    public boolean allowsCommand(Player player, String message) {
        Session session = active.get(player.getUniqueId());
        PluginCommand target = Bukkit.getPluginCommand(commandRoot(message));
        return inGame(player) && session != null && target != null && GAME_PLUGINS.contains(target.getPlugin().getName())
                && session.game().plugins.contains(target.getPlugin().getName());
    }

    public void open(Player player) {
        if (menus == null || !eligible(player)) return;
        var menu = menus.screen("Minigames");
        for (Minigame game : Minigame.values()) menu.add(icon(player, game));
        menu.show(player);
    }

    private IconMenu.Icon icon(Player player, Minigame game) {
        GameLauncher launcher = launchers.get(game);
        if (launcher == null || !launcher.available()) {
            return new IconMenu.Icon(game.icon, game.title, "Currently unavailable.\n" + game.description, null)
                    .withColor(NamedTextColor.DARK_GRAY);
        }
        return new IconMenu.Icon(game.icon, game.title, occupancy(game, launcher) + "\n" + game.description,
                () -> join(player, game)).withClick("Click to play!");
    }

    private String occupancy(Minigame game, GameLauncher launcher) {
        String playing = launcher.playing() + " playing";
        return game.solo() ? playing : playing + " · " + queue.size(game) + " in queue";
    }

    private boolean eligible(Player player) {
        return player.isOnline() && !player.isDead() && competition.isAuthenticated(player)
                && !competition.isCameraPreviewing(player) && player.getWorld().equals(worlds.hubWorld());
    }

    private String blockedReason(Player player) {
        if (!player.isOnline() || player.isDead()) return "You can't join a minigame right now.";
        if (!competition.isAuthenticated(player)) return "Sign in before joining a minigame.";
        if (competition.isCameraPreviewing(player)) return "Exit the camera preview before joining a minigame.";
        if (inGame(player)) return "You are already in a minigame. Use /leave to exit it.";
        if (!player.getWorld().equals(worlds.hubWorld())) return "Return to the hub to join a minigame. Use /hub.";
        return null;
    }

    public void play(Player player, String[] arguments) {
        if (menus == null) {
            tell(player, "Minigames are not enabled on this server.", NamedTextColor.YELLOW);
            return;
        }
        if (arguments.length > 0) {
            Optional<Minigame> game = Minigame.find(arguments[0]);
            if (game.isPresent()) join(player, game.get());
            else tell(player, "Unknown minigame. Choose one of: " + String.join(", ", gameIds()) + ".", NamedTextColor.YELLOW);
            return;
        }
        String reason = blockedReason(player);
        if (reason == null) open(player);
        else tell(player, reason, NamedTextColor.YELLOW);
    }

    public List<String> complete(String[] arguments) {
        if (arguments.length != 1) return List.of();
        String prefix = arguments[0].toLowerCase(Locale.ROOT);
        return gameIds().stream().filter(id -> id.startsWith(prefix)).toList();
    }

    private List<String> gameIds() {
        return Stream.of(Minigame.values()).map(game -> game.id).toList();
    }

    private void join(Player player, Minigame game) {
        String reason = blockedReason(player);
        if (reason != null) {
            tell(player, reason, NamedTextColor.YELLOW);
            return;
        }
        GameLauncher launcher = launchers.get(game);
        if (launcher == null || !launcher.available()) {
            tell(player, game.title + " is unavailable right now. Please try again later.", NamedTextColor.YELLOW);
            return;
        }
        if (game.solo()) {
            start(player, game, launcher::join);
            return;
        }
        if (queue.holds(player, game) || !joinForming(player, game, launcher)) waitInQueue(player, game);
    }

    /** Joins an arena that is counting down. A refusal is not reported: the player simply waits in the queue instead. */
    private boolean joinForming(Player player, Minigame game, GameLauncher launcher) {
        return launcher.startingArena().map(opening -> enter(player, game, opening::join, false).joined()).orElse(false);
    }

    private void waitInQueue(Player player, Minigame game) {
        competition.cancelHubTravel(player);
        playAgain.withdraw(player);
        queue.enqueue(player, game);
    }

    private void start(Player player, Minigame game, Function<Player, GameLauncher.JoinResult> entry) {
        GameLauncher.JoinResult result = enter(player, game, entry, true);
        if (!result.joined()) tell(player, result.message(), NamedTextColor.YELLOW);
    }

    private GameLauncher.JoinResult send(Player player, Minigame game, GameLauncher.Opening opening) {
        String reason = blockedReason(player);
        if (reason != null) return GameLauncher.JoinResult.failure(reason);
        return enter(player, game, opening::join, true);
    }

    /**
     * Moves the player into the game. Their Play Again paper and Leave Queue dye come out first so the game plugin never
     * saves them; after a refusal the dye returns, and so does the paper unless {@code reofferOnFailure} is false.
     */
    private GameLauncher.JoinResult enter(Player player, Minigame game, Function<Player, GameLauncher.JoinResult> entry,
                                          boolean reofferOnFailure) {
        competition.cancelHubTravel(player);
        Optional<Minigame> offered = playAgain.withdraw(player);
        queue.clearTicket(player);
        GameLauncher.JoinResult result = attempt(player, entry);
        if (!result.joined()) {
            if (reofferOnFailure) offered.ifPresent(previous -> playAgain.offer(player, previous));
            queue.restoreTicket(player);
            return result;
        }
        queue.remove(player);
        active.put(player.getUniqueId(), new Session(game));
        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.2f);
        return result;
    }

    private GameLauncher.JoinResult attempt(Player player, Function<Player, GameLauncher.JoinResult> entry) {
        try {
            return entry.apply(player);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not send " + player.getUniqueId() + " into a minigame.", failure);
            return GameLauncher.JoinResult.failure("That minigame could not be opened. Please try again later.");
        }
    }

    public void leaveGame(Player player) {
        if (!inGame(player)) {
            if (!queue.leave(player)) tell(player, "You are not in a minigame.", NamedTextColor.YELLOW);
            return;
        }
        Session leaving = active.get(player.getUniqueId());
        launchers.values().stream().filter(launcher -> launcher.playing(player)).findFirst()
                .ifPresent(launcher -> launcher.leave(player));
        if (inGame(player)) Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (active.get(player.getUniqueId()) == leaving) returnIfStillInside(player);
        }, LEAVE_GRACE_TICKS);
    }

    private void returnIfStillInside(Player player) {
        if (!player.isOnline() || !inGame(player)) return;
        UUID playerId = player.getUniqueId();
        returning.add(playerId);
        try {
            competition.teleportHub(player);
        } finally {
            returning.remove(playerId);
        }
    }

    private static String commandRoot(String message) {
        String stripped = message.strip();
        if (stripped.startsWith("/")) stripped = stripped.substring(1);
        return stripped.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
    }

    private static boolean isGameCommand(String root) {
        if (root.isEmpty()) return false;
        PluginCommand target = Bukkit.getPluginCommand(root);
        return target != null && GAME_PLUGINS.contains(target.getPlugin().getName());
    }

    static void tell(Player player, String message, NamedTextColor color) {
        player.sendMessage(InstructionText.text(message, color));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        String root = commandRoot(event.getMessage());
        if (root.isEmpty()) return;
        boolean playing = inGame(player);
        if (LEAVE_COMMANDS.contains(root) && (playing || queue.gameOf(player).isPresent())) {
            event.setCancelled(true);
            leaveGame(player);
            return;
        }
        boolean gameCommand = isGameCommand(root);
        if (!playing && gameCommand) {
            event.setCancelled(true);
            tell(player, HUB_ONLY, NamedTextColor.YELLOW);
        } else if (playing && !COMMANDS_IN_GAME.contains(root) && !allowsCommand(player, event.getMessage())) {
            event.setCancelled(true);
            tell(player, LEAVE_FIRST, NamedTextColor.YELLOW);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        playAgain.removeItems(event.getPlayer());
        queue.clearTicket(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        active.remove(playerId);
        returning.remove(playerId);
        playAgain.withdraw(player);
        queue.remove(player);
        if (forms != null) forms.clear(player);
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        World now = player.getWorld();
        boolean inHub = now.equals(worlds.hubWorld());
        if (!inHub) {
            playAgain.withdraw(player);
            leaveQueueFor(player, now);
            if (forms != null) forms.clear(player);
        }
        if (!ownsWorld(event.getFrom()) || ownsWorld(now)) return;
        Session session = active.remove(player.getUniqueId());
        if (inHub) restoreHubLater(player, session == null ? null : session.game());
        else Bukkit.getScheduler().runTask(plugin, () -> sendToHub(player));
    }

    /** Leaving the hub for a game is silent; leaving it for anywhere else tells the player they left the queue. */
    private void leaveQueueFor(Player player, World destination) {
        if (ownsWorld(destination)) queue.remove(player);
        else queue.leave(player);
    }

    /** The game plugins restore the inventory they saved as they send the player back, so the kit follows them. */
    private void restoreHubLater(Player player, Minigame game) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || !player.getWorld().equals(worlds.hubWorld())) return;
            competition.restoreHubState(player);
            boolean busy = active.containsKey(player.getUniqueId()) || queue.gameOf(player).isPresent();
            if (game != null && !busy) playAgain.offer(player, game);
        }, RESTORE_DELAY_TICKS);
    }

    private void sendToHub(Player player) {
        World world = player.getWorld();
        boolean elsewhere = !ownsWorld(world) && !world.equals(worlds.hubWorld())
                && !world.equals(worlds.authenticationSpawn().getWorld());
        if (player.isOnline() && elsewhere) competition.teleportHub(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Location to = event.getTo();
        if (to == null || to.getWorld() == null) return;
        Player player = event.getPlayer();
        World origin = event.getFrom().getWorld();
        World destination = to.getWorld();
        if (ownsWorld(destination)) {
            if (!mayEnter(player, origin)) event.setCancelled(true);
            return;
        }
        if (!active.containsKey(player.getUniqueId()) || !ownsWorld(origin)) return;
        if (destination.equals(worlds.authenticationSpawn().getWorld())) return;
        if (destination.equals(worlds.hubWorld()) && event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN) return;
        event.setCancelled(true);
        tell(player, "Use /leave to return to the hub.", NamedTextColor.YELLOW);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPortal(PlayerPortalEvent event) {
        onTeleport(event);
    }

    private boolean mayEnter(Player player, World origin) {
        return competition.isAuthenticated(player) && origin != null
                && (origin.equals(worlds.hubWorld()) || ownsWorld(origin));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        if (!inGame(event.getPlayer())) return;
        World target = event.getRespawnLocation().getWorld();
        if (!ownsWorld(target) && !worlds.hubWorld().equals(target)) event.setRespawnLocation(worlds.hubSpawn());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onUse(PlayerInteractEvent event) {
        Optional<Minigame> offered = playAgain.gameOf(event.getItem());
        boolean leaving = queue.ticketGame(event.getItem()).isPresent();
        if (offered.isEmpty() && !leaving) return;
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND || !event.getAction().isRightClick()) return;
        Player player = event.getPlayer();
        if (leaving) leaveQueueWithItem(player);
        else join(player, offered.get());
    }

    private void leaveQueueWithItem(Player player) {
        if (!queue.leave(player)) queue.clearTicket(player);
    }

    private boolean isHubTicket(ItemStack item) {
        return playAgain.gameOf(item).isPresent() || queue.ticketGame(item).isPresent();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        boolean involved = isHubTicket(event.getCurrentItem()) || isHubTicket(event.getCursor());
        if (involved && (ITEM_DROPS.contains(event.getAction()) || event.getClickedInventory() != player.getInventory())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (isHubTicket(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        if (isHubTicket(event.getMainHandItem()) || isHubTicket(event.getOffHandItem())) event.setCancelled(true);
    }

    @Override
    public void close() {
        if (lobbyTask != null) lobbyTask.cancel();
        if (leaderboardTask != null) leaderboardTask.cancel();
        closeQuietly("hub leaderboards", leaderboards);
        closeQuietly("Grand Prix records", records);
        HandlerList.unregisterAll(this);
        playAgain.close();
        queue.close();
        if (jumpPads != null) jumpPads.close();
        if (launchPads != null) launchPads.close();
        launchers.values().forEach(GameLauncher::close);
        launchers.clear();
        if (menus != null) menus.close();
        if (forms != null) forms.close();
        leaderboards = null;
        active.clear();
        returning.clear();
    }

    /** One part failing to close must not stop the rest of {@link #close()}. */
    private void closeQuietly(String what, AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not close the " + what + ".", failure);
        }
    }
}
