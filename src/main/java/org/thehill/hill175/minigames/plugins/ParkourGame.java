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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.thehill.hill175.minigames.arena.ParkourCourse;

public final class ParkourGame implements PublishedGame, Listener {
    private static final String COURSE = "hill175_parkour_masters";
    private static final String CREATOR = "Hill175";

    private final JavaPlugin hill;
    private final World world;
    private final Location hubSpawn;
    private final Map<Player, Consumer<Player>> runners = new HashMap<>();
    private final Map<Player, BukkitTask> finishing = new HashMap<>();
    private Parkour parkour;
    private ParkourCourse geometry;
    private Course course;
    private BukkitTask monitor;

    public ParkourGame(JavaPlugin hill, World world, Location hubSpawn) {
        this.hill = hill;
        this.world = world;
        this.hubSpawn = hubSpawn.clone();
    }

    @Override
    public void prepare() {
        if (course != null) return;
        if (!(Bukkit.getPluginManager().getPlugin("Parkour") instanceof Parkour upstream)
                || !upstream.isEnabled()) {
            throw new IllegalStateException("Parkour is unavailable");
        }
        parkour = upstream;

        var courses = parkour.getCourseManager();
        restoreCourseFile();
        CourseConfig config = parkour.getConfigManager().getCourseConfig(COURSE);
        if (config.contains("Name") && !CREATOR.equals(config.getCreator())) {
            throw new IllegalStateException("The Parkour course " + COURSE + " is already in use");
        }
        geometry = ParkourCourse.install(world, 640, 96, 0);
        config.set("Name", COURSE);
        config.setCreator(CREATOR);
        config.setCourseDisplayName("Parkour Masters");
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
            throw new IllegalStateException("Parkour could not read the Parkour Masters course");
        }
        if (!courses.doesCourseExist(COURSE)) courses.getCourseNames().add(COURSE);
        var database = parkour.getDatabaseManager();
        if (database.getCourseId(COURSE, false) < 0) database.insertCourse(COURSE);
        Bukkit.getPluginManager().registerEvents(this, hill);
        monitor = Bukkit.getScheduler().runTaskTimer(hill, this::tick, 1L, 1L);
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

    @Override
    public void start(String gameId, List<Player> players, Consumer<Player> finished) {
        if (course == null || !parkour.isEnabled() || !runners.isEmpty()) {
            throw new IllegalStateException("The Parkour course is unavailable");
        }
        for (Player player : players) {
            if (parkour.getParkourSessionManager().isPlaying(player)) {
                throw new IllegalStateException("A player already has an active Parkour session");
            }
        }
        for (Player player : players) {
            runners.put(player, finished);
            parkour.getPlayerManager().joinCourse(player, course, true);
            if (!world.equals(player.getWorld()) && !player.teleport(geometry.start())) {
                throw new IllegalStateException("Parkour could not place a player on the course");
            }
            player.setGameMode(GameMode.ADVENTURE);
        }
    }

    @Override
    public void leave(Player player) {
        if (!runners.containsKey(player) || finishing.containsKey(player)) return;
        if (parkour.isEnabled() && session(player) != null) {
            parkour.getPlayerManager().leaveCourse(player, true);
        }
        complete(player);
    }

    private void tick() {
        for (Player player : List.copyOf(runners.keySet())) {
            if (finishing.containsKey(player)) continue;
            ParkourSession session = parkour.isEnabled() ? session(player) : null;
            if (session == null) {
                complete(player);
                continue;
            }
            Location feet = player.getLocation();
            if (geometry.fell(feet)) {
                parkour.getPlayerManager().playerDie(player);
                if (session(player) != null) player.setGameMode(GameMode.ADVENTURE);
                player.setVelocity(new Vector());
                player.setFallDistance(0);
            } else if (player.isOnGround()) {
                parkour.getPlayerManager().manuallyIncreaseCheckpoint(player, geometry.checkpointAt(feet));
                if (session.hasAchievedAllCheckpoints() && geometry.finishAt(feet)) {
                    parkour.getPlayerManager().finishCourse(player);
                }
            }
        }
    }

    @EventHandler
    public void onParkourEvent(ParkourEvent event) {
        if (!COURSE.equals(event.getCourseName()) || !runners.containsKey(event.getPlayer())) return;
        Player player = event.getPlayer();
        if (event instanceof ParkourFinishEvent) {
            // The upstream event precedes the scheduled player restoration.
            long delay = Math.max(1, parkour.getParkourConfig().getLong("OnFinish.TeleportDelay")) + 1L;
            finishing.put(player, Bukkit.getScheduler().runTaskLater(hill, () -> complete(player), delay));
        } else if (event instanceof ParkourLeaveEvent && !finishing.containsKey(player)) {
            finishing.put(player, Bukkit.getScheduler().runTask(hill, () -> complete(player)));
        }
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
        Consumer<Player> callback = runners.remove(player);
        if (callback != null) callback.accept(player);
    }

    @Override
    public void close() {
        if (monitor != null) monitor.cancel();
        HandlerList.unregisterAll(this);
        for (Player player : List.copyOf(runners.keySet())) {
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
