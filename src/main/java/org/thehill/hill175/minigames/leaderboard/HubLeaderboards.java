package org.thehill.hill175.minigames.leaderboard;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TextDisplay;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Floating Hypixel-style leaderboards beside the hub spawn: Parkour on one side and the Hill Grand Prix on the other.
 * Each board is one text display, which Geyser also shows to Bedrock players, so the whole board lives in its text.
 * Everything here runs on the server thread.
 */
public final class HubLeaderboards implements AutoCloseable {
    public static final String BOARD_TAG = "hill175_leaderboard";
    public static final String PARKOUR_TAG = "hill175_leaderboard_parkour";
    public static final String GRAND_PRIX_TAG = "hill175_leaderboard_grand_prix";
    /** Blocks ahead of the spawn, in the direction it faces (snapped to a quarter turn). */
    static final double FORWARD_OFFSET = 4.0;
    /** Blocks to each side: the Parkour board to the left of that direction, the Grand Prix board to the right. */
    static final double SIDE_OFFSET = 6.0;
    /** Text grows upward from this height above the spawn's feet. */
    static final double HEIGHT_OFFSET = 0.6;
    /** How many blocks a board may climb to clear solid blocks. */
    static final int MAX_RAISE = 3;
    private static final int ROW_LIMIT = 10;
    private static final long REFRESH_TICKS = 60L * 20L;
    private static final int LINE_WIDTH = 400;
    private static final float VIEW_RANGE = 32.0f;
    private static final float DISPLAY_WIDTH = 5.0f;
    private static final float DISPLAY_HEIGHT = 4.0f;

    private static final class Board {
        final String tag;
        final Location spot;
        UUID entityId;

        Board(String tag, Location spot) {
            this.tag = tag;
            this.spot = spot;
        }
    }

    private final JavaPlugin plugin;
    private final World hubWorld;
    private final String parkourCourse;
    private final GrandPrixRecords records;
    private final Board parkourBoard;
    private final Board grandPrixBoard;
    private ParkourTimes parkourTimes;
    private List<LeaderboardText.Row> parkourRows = List.of();
    private BukkitTask refreshTask;
    private boolean started;
    private boolean closed;

    /**
     * @param parkourCourse the Parkour course name to list, or null for no Parkour board
     * @param records       the Grand Prix records to list, or null for no Grand Prix board
     */
    public HubLeaderboards(JavaPlugin plugin, World hubWorld, Location hubSpawn, String parkourCourse, GrandPrixRecords records) {
        this.plugin = plugin;
        this.hubWorld = hubWorld;
        this.parkourCourse = parkourCourse;
        this.records = records;
        parkourBoard = new Board(PARKOUR_TAG, boardSpot(hubWorld, hubSpawn, -1));
        grandPrixBoard = new Board(GRAND_PRIX_TAG, boardSpot(hubWorld, hubSpawn, 1));
    }

    /**
     * Places this run's boards and starts keeping them current. The boards are never saved with the world: their two
     * chunks hold a plugin ticket, so the boards stay loaded for the whole run and a restart simply draws them again.
     */
    public void start() {
        if (started || closed) return;
        started = true;
        raiseClear(parkourBoard.spot);
        raiseClear(grandPrixBoard.spot);
        parkourBoard.spot.getChunk().addPluginChunkTicket(plugin);
        grandPrixBoard.spot.getChunk().addPluginChunkTicket(plugin);
        removeStaleBoards();
        if (parkourCourse != null) spawn(parkourBoard, LeaderboardText.parkour(List.of()));
        if (records != null) startGrandPrix();
        plugin.getLogger().info("Hub leaderboard displays in " + hubWorld.getName()
                + ", Parkour " + status(parkourBoard) + ", Grand Prix " + status(grandPrixBoard) + ".");
        if (parkourCourse != null) startParkour();
        refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, this::refreshAll, REFRESH_TICKS, REFRESH_TICKS);
    }

    private String status(Board board) {
        if (board.entityId == null) return "disabled";
        return hubWorld.getEntity(board.entityId) instanceof TextDisplay display && display.isValid()
                && display.getScoreboardTags().contains(board.tag) ? "ready" : "missing";
    }

    @Override
    public void close() {
        closed = true;
        if (refreshTask != null) refreshTask.cancel();
        refreshTask = null;
        if (parkourTimes != null) parkourTimes.close();
        parkourTimes = null;
        remove(parkourBoard);
        remove(grandPrixBoard);
        if (started) {
            parkourBoard.spot.getChunk().removePluginChunkTicket(plugin);
            grandPrixBoard.spot.getChunk().removePluginChunkTicket(plugin);
        }
    }

    /**
     * Where a board hangs. {@code side} is -1 for the Parkour board and 1 for the Grand Prix board. Forward is the
     * spawn's facing snapped to the nearest 90 degrees and right is forward turned 90 degrees clockwise seen from above.
     */
    static Location boardSpot(World world, Location spawn, int side) {
        int quarterTurns = Math.floorMod(Math.round(spawn.getYaw() / 90.0f), 4);
        int forwardX = quarterTurns == 1 ? -1 : quarterTurns == 3 ? 1 : 0;
        int forwardZ = quarterTurns == 0 ? 1 : quarterTurns == 2 ? -1 : 0;
        int rightX = -forwardZ;
        int rightZ = forwardX;
        return new Location(world,
                spawn.getX() + forwardX * FORWARD_OFFSET + rightX * side * SIDE_OFFSET,
                spawn.getY() + HEIGHT_OFFSET,
                spawn.getZ() + forwardZ * FORWARD_OFFSET + rightZ * side * SIDE_OFFSET);
    }

    /** Loads the spot's chunk and lifts the spot, a block at a time, until neither its block nor the one above is solid. */
    private static void raiseClear(Location spot) {
        spot.getChunk().load();
        for (int raised = 0; raised < MAX_RAISE && isBlocked(spot); raised++) spot.add(0.0, 1.0, 0.0);
    }

    private static boolean isBlocked(Location spot) {
        Block block = spot.getBlock();
        return block.isSolid() || block.getRelative(0, 1, 0).isSolid();
    }

    private void removeStaleBoards() {
        for (Entity entity : hubWorld.getEntities()) {
            if (entity.getScoreboardTags().contains(BOARD_TAG)) entity.remove();
        }
    }

    private void startGrandPrix() {
        spawn(grandPrixBoard, LeaderboardText.grandPrix(List.of(), null));
        records.onChange(this::redrawGrandPrix);
        redrawGrandPrix();
    }

    private void startParkour() {
        try {
            parkourTimes = new ParkourTimes(plugin, parkourCourse, ROW_LIMIT, this::showParkour);
            parkourTimes.start();
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not read the Parkour times for the hub leaderboard.", failure);
        }
    }

    private void spawn(Board board, Component text) {
        board.spot.getChunk().load();
        TextDisplay display = hubWorld.spawn(board.spot, TextDisplay.class, created -> {
            created.text(text);
            created.setBillboard(Display.Billboard.CENTER);
            created.setAlignment(TextDisplay.TextAlignment.CENTER);
            created.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
            created.setTextOpacity((byte) 255);
            created.setShadowed(true);
            created.setSeeThrough(false);
            created.setDefaultBackground(false);
            created.setLineWidth(LINE_WIDTH);
            created.setDisplayWidth(DISPLAY_WIDTH);
            created.setDisplayHeight(DISPLAY_HEIGHT);
            created.setViewRange(VIEW_RANGE);
            created.setGravity(false);
            created.setInvulnerable(true);
            created.setSilent(true);
            created.setPersistent(false);
            created.addScoreboardTag(BOARD_TAG);
            created.addScoreboardTag(board.tag);
        });
        board.entityId = display.getUniqueId();
    }

    /** Updates a board, or draws it again if it has gone; a board whose chunk is not loaded waits for the next refresh. */
    private void show(Board board, Component text) {
        if (closed || board.entityId == null) return;
        if (Bukkit.getEntity(board.entityId) instanceof TextDisplay display) display.text(text);
        else if (hubWorld.isChunkLoaded(board.spot.getBlockX() >> 4, board.spot.getBlockZ() >> 4)) spawn(board, text);
    }

    private void remove(Board board) {
        if (board.entityId == null) return;
        Entity entity = Bukkit.getEntity(board.entityId);
        if (entity != null) entity.remove();
        board.entityId = null;
    }

    private void showParkour(List<LeaderboardText.Row> rows) {
        parkourRows = List.copyOf(rows);
        redrawParkour();
    }

    private void redrawParkour() {
        show(parkourBoard, LeaderboardText.parkour(parkourRows));
    }

    private void redrawGrandPrix() {
        if (closed || records == null) return;
        List<LeaderboardText.Row> rows = records.topRaces(ROW_LIMIT).stream()
                .map(entry -> new LeaderboardText.Row(LeaderboardText.displayName(entry.name()), LeaderboardText.formatTicks(entry.raceTicks())))
                .toList();
        LeaderboardText.Row fastestLap = records.fastestLap()
                .map(entry -> new LeaderboardText.Row(LeaderboardText.displayName(entry.name()), LeaderboardText.formatTicks(entry.lapTicks())))
                .orElse(null);
        show(grandPrixBoard, LeaderboardText.grandPrix(rows, fastestLap));
    }

    /** Reads the Parkour times again and redraws both boards, which also restores any board whose chunk was reloaded. */
    private void refreshAll() {
        try {
            if (records != null) redrawGrandPrix();
            if (parkourTimes != null) parkourTimes.refresh();
            if (parkourCourse != null) redrawParkour();
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not refresh the hub leaderboards.", failure);
        }
    }
}
