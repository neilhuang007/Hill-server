package org.thehill.hill175.minigames.leaderboard;

import io.github.a5h73y.parkour.Parkour;
import io.github.a5h73y.parkour.database.DatabaseManager;
import io.github.a5h73y.parkour.database.TimeEntry;
import io.github.a5h73y.parkour.event.ParkourFinishEvent;
import io.github.a5h73y.parkour.utility.PlayerUtils;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Reads the best Parkour times of one course. The published plugin keeps them in a database that blocks, so each read
 * runs off the server thread and the finished rows come back to it. A burst of finishes triggers one read, a short
 * while after the last one because the plugin inserts a time asynchronously after it announces the finish.
 */
final class ParkourTimes implements Listener {
    private static final int FETCH_LIMIT_FACTOR = 3;
    private static final long FINISH_DELAY_TICKS = 60L;
    private static final long WARNING_INTERVAL_MILLIS = 60_000L;
    private static final String UNKNOWN_PLAYER = "Unknown Player";
    private static final Pattern PLAYER_ID = Pattern.compile("[0-9a-f]{32}");

    private final JavaPlugin plugin;
    private final String course;
    private final int rowLimit;
    private final Consumer<List<LeaderboardText.Row>> sink;
    private BukkitTask finishRefresh;
    private boolean closed;
    private boolean querying;
    private boolean queued;
    private long lastWarning;

    /** The sink receives the rows (empty when there are none or the plugin cannot be read) on the server thread. */
    ParkourTimes(JavaPlugin plugin, String course, int rowLimit, Consumer<List<LeaderboardText.Row>> sink) {
        this.plugin = plugin;
        this.course = course;
        this.rowLimit = rowLimit;
        this.sink = sink;
    }

    void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        refresh();
    }

    void close() {
        closed = true;
        if (finishRefresh != null) finishRefresh.cancel();
        finishRefresh = null;
        HandlerList.unregisterAll(this);
    }

    /** Reads the times again, or after the read in progress when one is already running. */
    void refresh() {
        if (closed) return;
        if (querying) {
            queued = true;
            return;
        }
        DatabaseManager database = database();
        if (database == null) {
            sink.accept(List.of());
            return;
        }
        querying = true;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> read(database));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFinish(ParkourFinishEvent event) {
        if (!course.equals(event.getCourseName()) || closed) return;
        if (finishRefresh != null) finishRefresh.cancel();
        finishRefresh = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            finishRefresh = null;
            refresh();
        }, FINISH_DELAY_TICKS);
    }

    private DatabaseManager database() {
        try {
            if (!(Bukkit.getPluginManager().getPlugin("Parkour") instanceof Parkour parkour) || !parkour.isEnabled()) return null;
            return parkour.getDatabaseManager();
        } catch (RuntimeException | LinkageError failure) {
            warn(failure);
            return null;
        }
    }

    /** Runs on an asynchronous thread. */
    private void read(DatabaseManager database) {
        List<TimeEntry> entries = List.of();
        Throwable failure = null;
        try {
            entries = database.getTopCourseResults(course, rowLimit * FETCH_LIMIT_FACTOR);
        } catch (RuntimeException | LinkageError error) {
            failure = error;
        }
        List<TimeEntry> read = entries;
        Throwable readFailure = failure;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> finish(read, readFailure));
        } catch (RuntimeException disabled) {
            // The plugin is shutting down, so nobody is left to show the rows to.
        }
    }

    private void finish(List<TimeEntry> entries, Throwable failure) {
        querying = false;
        if (closed) return;
        if (failure != null) warn(failure);
        sink.accept(failure == null ? rows(entries) : List.of());
        if (!queued) return;
        queued = false;
        refresh();
    }

    /** Each player appears once with their best time. Names are looked up here, on the server thread. */
    private List<LeaderboardText.Row> rows(List<TimeEntry> entries) {
        Map<String, LeaderboardText.Row> best = new LinkedHashMap<>();
        for (TimeEntry entry : entries) {
            if (best.size() >= rowLimit) break;
            if (entry.getPlayerId() == null || entry.getTime() <= 0) continue;
            // Parkour adds UUID separators itself. A malformed id must not interrupt the entire board refresh.
            String id = entry.getPlayerId().replace("-", "").toLowerCase(Locale.ROOT);
            if (!PLAYER_ID.matcher(id).matches() || best.containsKey(id)) continue;
            String name = PlayerUtils.findPlayerName(id);
            String shown = UNKNOWN_PLAYER.equals(name) ? null : name;
            best.put(id, new LeaderboardText.Row(LeaderboardText.displayName(shown), LeaderboardText.formatMillis(entry.getTime())));
        }
        return List.copyOf(best.values());
    }

    private void warn(Throwable failure) {
        long now = System.currentTimeMillis();
        if (lastWarning != 0L && now - lastWarning < WARNING_INTERVAL_MILLIS) return;
        lastWarning = now;
        plugin.getLogger().warning("Could not read the Parkour leaderboard for " + course + ": " + failure);
    }
}
