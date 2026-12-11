package org.thehill.hill175.minigames.plugins;

import io.github.a5h73y.parkour.Parkour;
import io.github.a5h73y.parkour.event.ParkourEvent;
import io.github.a5h73y.parkour.event.ParkourFinishEvent;
import io.github.a5h73y.parkour.event.ParkourLeaveEvent;
import io.github.a5h73y.parkour.type.course.Course;
import io.github.a5h73y.parkour.type.course.CourseConfig;
import io.github.a5h73y.parkour.type.player.session.ParkourSession;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.thehill.hill175.blueprint.CampusGameCopy;
import org.thehill.hill175.minigames.arena.ParkourCourse;
import org.thehill.hill175.ui.InstructionText;

public final class ParkourGame implements Listener {
    private static final String COURSE = "hill175_campus_rooftops_v4";
    private static final String CREATOR = "Hill175";
    private static final int CHECKPOINT_ITEM_SLOT = 8;
    private static final int CHECKPOINT_ITEM_COOLDOWN_TICKS = 20;
    private static final Title.Times LANDMARK_TIMES = Title.Times.times(Duration.ofMillis(150), Duration.ofMillis(1400), Duration.ofMillis(350));

    private final JavaPlugin hill;
    private final World world;
    private final Location hubSpawn;
    private final NamespacedKey checkpointItemKey;
    private final Set<Player> runners = new HashSet<>();
    private final Map<Player, BukkitTask> finishing = new HashMap<>();
    private Parkour parkour;
    private ParkourCourse geometry;
    private Course course;
    private BukkitTask monitor;
    private int tickCount;
    private String mapLabel;
    private String displayName = ParkourCourse.FALLBACK_NAME;

    public ParkourGame(JavaPlugin hill, World world, Location hubSpawn) {
        this.hill = hill;
        this.world = world;
        this.hubSpawn = hubSpawn.clone();
        this.checkpointItemKey = new NamespacedKey(hill, "parkour_back_to_checkpoint");
    }

    public void prepare() {
        if (course != null) return;
        if (!(Bukkit.getPluginManager().getPlugin("Parkour") instanceof Parkour upstream)
                || !upstream.isEnabled()) {
            throw new IllegalStateException("Parkour is unavailable");
        }
        parkour = upstream;

        geometry = ParkourCourse.install(world);
        displayName = geometry.displayName();
        mapLabel = CampusGameCopy.mapLabel(world);
        world.setSpawnLocation(geometry.start());
        var courses = parkour.getCourseManager();
        restoreCourseFile();
        CourseConfig config = parkour.getConfigManager().getCourseConfig(COURSE);
        if (config.contains("Name") && !CREATOR.equals(config.getCreator())) {
            throw new IllegalStateException("The Parkour course " + COURSE + " is already in use");
        }
        config.set("Name", COURSE);
        config.setCreator(CREATOR);
        config.setCourseDisplayName(displayName);
        config.setChallengeOnly(true);
        config.setHasFallDamage(false);
        config.setResumable(false);
        config.setParkourKit("none");
        config.setMaterialPrize("AIR", 0, "");
        var lobbies = parkour.getConfigManager().getLobbyConfig();
        if (!lobbies.doesDefaultLobbyExist()) lobbies.setLobbyLocation("default", hubSpawn);
        lobbies.setLobbyLocation(COURSE, hubSpawn);
        parkour.getLobbyManager().clearCache(COURSE);
        config.setLinkedLobby(COURSE);
        for (int checkpoint = 0; checkpoint <= geometry.checkpointCount(); checkpoint++) {
            config.createCheckpointData(geometry.respawn(checkpoint), checkpoint);
        }
        config.setReadyStatus(true);
        courses.clearCache(COURSE);
        course = courses.findByName(COURSE);
        if (course == null || course.getNumberOfCheckpoints() != geometry.checkpointCount()) {
            course = null;
            throw new IllegalStateException("Parkour could not read the " + displayName + " course");
        }
        if (!courses.doesCourseExist(COURSE)) courses.getCourseNames().add(COURSE);
        var database = parkour.getDatabaseManager();
        if (database.getCourseId(COURSE, false) < 0) database.insertCourse(COURSE);
        Bukkit.getPluginManager().registerEvents(this, hill);
        monitor = Bukkit.getScheduler().runTaskTimer(hill, this::tick, 1L, 1L);
    }

    private void showLandmark(Player player, String name) {
        player.showTitle(Title.title(Component.text(name, NamedTextColor.WHITE),
                Component.text(displayName, NamedTextColor.AQUA), LANDMARK_TIMES));
    }

    private void restoreCourseFile() {
        Path live = CourseConfig.getCourseConfigFile(COURSE).toPath();
        Path parked = parkedCourseFile(live);
        if (!Files.exists(parked)) return;
        try {
            Files.move(parked, live);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not restore the managed Parkour course", failure);
        }
    }

    private static Path parkedCourseFile(Path live) {
        return live.resolveSibling(live.getFileName() + ".hill175-offline");
    }

    public boolean available() {
        return course != null && parkour.isEnabled();
    }

    public int playing() {
        return runners.size();
    }

    public boolean playing(Player player) {
        return runners.contains(player);
    }

    /** Starts the player on the course at once and alone. Any number of players may run at the same time. */
    public GameLauncher.JoinResult start(Player player) {
        if (!available()) return GameLauncher.JoinResult.failure("Parkour is unavailable right now.");
        if (runners.contains(player) || parkour.getParkourSessionManager().isPlaying(player)) {
            return GameLauncher.JoinResult.failure("You are already running a Parkour course.");
        }
        runners.add(player);
        try {
            parkour.getPlayerManager().joinCourse(player, course, true);
            if (session(player) == null || (!world.equals(player.getWorld()) && !player.teleport(geometry.start()))) {
                throw new IllegalStateException("Parkour could not place a player on the course");
            }
            player.setGameMode(GameMode.ADVENTURE);
            player.setFlying(false);
            player.setAllowFlight(false);
            giveCheckpointItem(player);
            showLandmark(player, geometry.checkpointName(0));
            player.sendMessage(InstructionText.text(welcome()));
        } catch (RuntimeException failure) {
            hill.getLogger().log(Level.WARNING, "Could not start Parkour for " + player.getUniqueId(), failure);
            leave(player);
            return GameLauncher.JoinResult.failure("Parkour could not start. Please try again.");
        }
        return GameLauncher.JoinResult.success();
    }

    private String welcome() {
        return displayName + " • " + mapLabel + " • " + geometry.checkpointName(0)
                + "\nA medium-difficulty rooftop run across the Athey Academic Center, the quad and the neighbouring buildings."
                + " Sparks mark the next landing. If you fall, you restart at your last checkpoint; the \"Back to checkpoint\" compass takes you there too.";
    }

    public void leave(Player player) {
        if (!runners.contains(player) || finishing.containsKey(player)) return;
        if (parkour.isEnabled() && session(player) != null) {
            parkour.getPlayerManager().leaveCourse(player, true);
        }
        complete(player);
    }

    private void tick() {
        boolean guide = ++tickCount % 10 == 0;
        for (Player player : List.copyOf(runners)) {
            if (finishing.containsKey(player)) continue;
            ParkourSession session = parkour.isEnabled() ? session(player) : null;
            if (session == null) {
                complete(player);
                continue;
            }
            if (player.isOnGround() && reachCheckpoint(player, session)) continue;
            int checkpoint = session.getCurrentCheckpoint();
            if (geometry.fell(player.getLocation(), checkpoint)) {
                player.sendActionBar(Component.text("Back to your last checkpoint.", NamedTextColor.GOLD));
                returnToCheckpoint(player);
            } else if (guide) {
                showGuides(player, checkpoint);
            }
        }
    }

    /** Advances the checkpoint the runner stands in or finishes the course; true when the run just ended. */
    private boolean reachCheckpoint(Player player, ParkourSession session) {
        Location feet = player.getLocation();
        int checkpoint = geometry.checkpointAt(feet);
        if (checkpoint == session.getCurrentCheckpoint() + 1) {
            parkour.getPlayerManager().manuallyIncreaseCheckpoint(player, checkpoint);
            String landmark = geometry.checkpointName(checkpoint);
            if (!landmark.isBlank()) showLandmark(player, landmark);
        }
        if (!session.hasAchievedAllCheckpoints() || !geometry.finishAt(feet)) return false;
        parkour.getPlayerManager().finishCourse(player);
        return true;
    }

    private void showGuides(Player player, int checkpoint) {
        List<Location> guides = geometry.nextGuides(player.getLocation(), checkpoint);
        for (int i = 0; i < guides.size(); i++) {
            Location target = guides.get(i).add(0, 0.18, 0);
            player.spawnParticle(Particle.WAX_ON, target, i == 0 ? 4 : 2, 0.18, 0.08, 0.18, 0);
        }
    }

    /** Sends a runner to their current checkpoint, the way a fall does. */
    private void returnToCheckpoint(Player player) {
        parkour.getPlayerManager().playerDie(player);
        ParkourSession recovered = session(player);
        if (recovered == null) return;
        int checkpoint = recovered.getCurrentCheckpoint();
        if (geometry.fell(player.getLocation(), checkpoint) && !player.teleport(geometry.respawn(checkpoint))) {
            leave(player);
            return;
        }
        player.setGameMode(GameMode.ADVENTURE);
        player.setVelocity(new Vector());
        player.setFallDistance(0);
    }

    @EventHandler
    public void onParkourEvent(ParkourEvent event) {
        if (!COURSE.equals(event.getCourseName()) || !runners.contains(event.getPlayer())) return;
        Player player = event.getPlayer();
        if (event instanceof ParkourFinishEvent) {
            // The upstream event precedes the scheduled player restoration.
            long delay = Math.max(1, parkour.getParkourConfig().getLong("OnFinish.TeleportDelay")) + 1L;
            finishing.put(player, Bukkit.getScheduler().runTaskLater(hill, () -> complete(player), delay));
        } else if (event instanceof ParkourLeaveEvent && !finishing.containsKey(player)) {
            finishing.put(player, Bukkit.getScheduler().runTask(hill, () -> complete(player)));
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onCheckpointItem(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (event.getHand() != EquipmentSlot.HAND || !event.getAction().isRightClick()) return;
        if (!isCheckpointItem(event.getItem()) || !runners.contains(player)) return;
        event.setCancelled(true);
        if (finishing.containsKey(player) || player.hasCooldown(Material.RECOVERY_COMPASS)) return;
        if (!parkour.isEnabled() || session(player) == null) return;
        player.setCooldown(Material.RECOVERY_COMPASS, CHECKPOINT_ITEM_COOLDOWN_TICKS);
        returnToCheckpoint(player);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        if (finishing.containsKey(event.getPlayer())) return;
        leave(event.getPlayer());
    }

    private ParkourSession session(Player player) {
        ParkourSession current = parkour.getParkourSessionManager().getParkourSessionIfPlaying(player);
        return current != null && COURSE.equals(current.getCourseName()) ? current : null;
    }

    private void complete(Player player) {
        BukkitTask task = finishing.remove(player);
        if (task != null) task.cancel();
        runners.remove(player);
        removeCheckpointItem(player);
    }

    private void giveCheckpointItem(Player player) {
        removeCheckpointItem(player);
        ItemStack compass = new ItemStack(Material.RECOVERY_COMPASS);
        compass.editMeta(meta -> {
            meta.displayName(Component.text("Back to checkpoint", NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(InstructionText.text("Right-click to return to your last checkpoint", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false)));
            meta.getPersistentDataContainer().set(checkpointItemKey, PersistentDataType.BOOLEAN, true);
        });
        PlayerInventory inventory = player.getInventory();
        ItemStack occupant = inventory.getItem(CHECKPOINT_ITEM_SLOT);
        if (occupant == null || occupant.isEmpty()) inventory.setItem(CHECKPOINT_ITEM_SLOT, compass);
        else inventory.addItem(compass);
    }

    private boolean isCheckpointItem(ItemStack item) {
        return item != null && item.getType() == Material.RECOVERY_COMPASS && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(checkpointItemKey, PersistentDataType.BOOLEAN);
    }

    /** Clears the compass wherever it sits, including copies left in saved player data by a crash. */
    private void removeCheckpointItem(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isCheckpointItem(inventory.getItem(slot))) inventory.setItem(slot, null);
        }
    }

    public void close() {
        if (monitor != null) monitor.cancel();
        HandlerList.unregisterAll(this);
        for (Player player : List.copyOf(runners)) {
            if (parkour.isEnabled() && session(player) != null) parkour.getPlayerManager().leaveCourse(player, true);
            complete(player);
        }
        if (course == null || !parkour.isEnabled()) return;
        course = null;
        var courses = parkour.getCourseManager();
        courses.getCourseNames().remove(COURSE);
        courses.clearCache(COURSE);
        // Parkour eagerly reads every course JSON before Hill has loaded its arena world.
        // Save the same file outside that discovery pattern until the arena is available.
        Path live = CourseConfig.getCourseConfigFile(COURSE).toPath();
        try {
            Files.move(live, parkedCourseFile(live));
        } catch (IOException failure) {
            hill.getLogger().log(Level.WARNING, "Could not park the managed Parkour course for restart.", failure);
        }
    }
}
