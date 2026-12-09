package org.thehill.hill175.minigames.plugins;

import dev.yours4nty.MinigamesCore;
import dev.yours4nty.managers.Arena;
import dev.yours4nty.managers.ArenaManager;
import dev.yours4nty.minigames.spleef.SpleefArena;
import dev.yours4nty.minigames.tntrun.TNTRunArena;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class SpleefRunGames implements PublishedGame {
    private static final int FLOOR = 96;
    private static final int ROUND_DEADLINE = 20 * 150;
    private static final int RESULT_TICKS = 40;

    private static final Map<String, Board> BOARDS = Map.of(
            "spleef", new Board("hill_spleef", "SPLEEF", "Spleef", Material.DIAMOND_SHOVEL, 0, -1, 91),
            "tnt_jump", new Board("hill_tnt_jump", "TNT_RUN", "TNT Jump", Material.STONE_PRESSURE_PLATE, 160, -14, 92),
            "tnt_run", new Board("hill_tnt_run", "TNT_RUN", "TNT Run", Material.TNT, 320, -1, 79));

    private record Board(String name, String type, String title, Material icon, int x, int spawnZ, int bottom) {}

    private static final class Match {
        private final Board board;
        private final Consumer<Player> finished;
        private final Map<UUID, Player> players = new LinkedHashMap<>();
        private final SpleefArena spleef;
        private final TNTRunArena run;
        private boolean solo;
        private int tick;
        private int finishAt = ROUND_DEADLINE;

        private Match(Board board, Consumer<Player> finished, SpleefArena spleef, TNTRunArena run) {
            this.board = board;
            this.finished = finished;
            this.spleef = spleef;
            this.run = run;
        }

        private String state() {
            return spleef == null ? run.getState().name() : spleef.getState().name();
        }

        private List<Player> alive() {
            return spleef == null ? run.getAlivePlayers().stream().map(p -> p.getPlayer()).toList()
                    : spleef.getAlivePlayers().stream().map(p -> p.getPlayer()).toList();
        }

        private void endWith(Player winner) {
            if (spleef == null) run.endGame(winner);
            else spleef.endGame(winner);
        }
    }

    private final JavaPlugin hill;
    private final World world;
    private MinigamesCore core;
    private ArenaManager arenas;
    private final Map<Board, Match> matches = new LinkedHashMap<>();
    private BukkitTask monitor;

    public SpleefRunGames(JavaPlugin hill, World world, Location hubSpawn) {
        this.hill = hill;
        this.world = world;
    }

    @Override
    public void prepare() {
        if (core != null) return;
        MinigamesCore published = (MinigamesCore) hill.getServer().getPluginManager().getPlugin("MinigamesCore");
        if (published == null || !published.isEnabled()) throw new IllegalStateException("MinigamesCore is unavailable");
        core = published;
        arenas = core.getArenaManager();
        try {
            core.getConfig().set("arena-disconnect-worlds", List.of(world.getName()));
            core.getConfig().set("tntrun.breakable-blocks", List.of("RED_WOOL", "BLUE_WOOL"));
            core.getConfig().set("tntrun.powerup-spawn-chance", 0);
            for (Board board : BOARDS.values()) {
                if (!arenas.exists(board.name) && !arenas.createArena(board.name, board.type, board.icon, board.title)) {
                    throw new IllegalStateException("Could not create the published arena " + board.name);
                }
            }
            for (Board board : BOARDS.values()) setup(board);
        } catch (RuntimeException error) {
            core = null;
            arenas = null;
            throw error;
        }
    }

    private void setup(Board board) {
        ArenaGeometry geometry = new ArenaGeometry(board);
        geometry.installLobby();
        geometry.restoreFloor();
        if (!arenas.updateSpawn(board.name, geometry.spawn()) || !arenas.updateLobby(board.name, geometry.lobby())
                || !arenas.updatePlayzone(board.name, new Location(world, board.x - 25, board.bottom, -25),
                        new Location(world, board.x + 25, FLOOR + 9, 25))) {
            throw new IllegalStateException("Could not configure the published arena " + board.name);
        }
        register(arenas.getArena(board.name));
    }

    private void register(Arena arena) {
        if (arena.getType().equals("SPLEEF")) core.getSpleefGame().getManager().registerArena(arena);
        else core.getTNTRunGame().getManager().registerArena(arena);
    }

    @Override
    public void start(String gameId, List<Player> players, Consumer<Player> finished) {
        Board board = BOARDS.get(gameId);
        if (board == null || matches.containsKey(board)) throw new IllegalStateException("Arena is unavailable: " + gameId);
        prepare();
        Arena arena = arenas.getArena(board.name);
        if (!arena.getPlayers().isEmpty()) throw new IllegalStateException("Arena is already occupied: " + gameId);
        new ArenaGeometry(board).restoreFloor();
        register(arena);
        Match match = new Match(board, finished, core.getSpleefGame().getManager().getArena(board.name),
                core.getTNTRunGame().getManager().getArena(board.name));
        matches.put(board, match);
        try {
            for (Player player : players.stream().filter(Player::isOnline).distinct().toList()) {
                player.getInventory().clear();
                player.setGameMode(GameMode.SURVIVAL);
                player.setAllowFlight(false);
                player.setFlying(false);
                player.setCollidable(false);
                player.setFoodLevel(20);
                player.setSaturation(20);
                match.players.put(player.getUniqueId(), player);
                if (!arenas.joinArena(player, arena)) throw new IllegalStateException("Could not join " + gameId);
            }
            match.solo = match.players.size() == 1;
            if (match.players.isEmpty()) {
                matches.remove(board);
                return;
            }
            begin(match);
            if (monitor == null) monitor = hill.getServer().getScheduler().runTaskTimer(hill, this::tick, 1, 1);
        } catch (RuntimeException error) {
            finish(match);
            throw error;
        }
    }

    private void begin(Match match) {
        if (match.spleef != null) {
            if (!match.solo) match.spleef.cancelCountdown();
            match.spleef.startGame();
            return;
        }
        if (!match.solo) match.run.cancelCountdown();
        var scheduler = hill.getServer().getScheduler();
        Set<Integer> existingTasks = scheduler.getPendingTasks().stream().map(BukkitTask::getTaskId).collect(Collectors.toSet());
        match.run.startGame();
        // The published jar creates a repeating powerup task for every start even with powerups disabled.
        for (BukkitTask task : scheduler.getPendingTasks()) {
            if (task.getOwner() == core && !existingTasks.contains(task.getTaskId())) task.cancel();
        }
    }

    public boolean isPlaying(Player player, String gameId) {
        Match match = matches.get(BOARDS.get(gameId));
        return match != null && match.state().equals("RUNNING") && match.alive().contains(player);
    }

    private void tick() {
        for (Match match : List.copyOf(matches.values())) {
            if (++match.tick >= match.finishAt || match.players.isEmpty()) {
                finish(match);
                continue;
            }
            String state = match.state();
            if (state.equals("ENDING")) {
                match.finishAt = Math.min(match.finishAt, match.tick + RESULT_TICKS);
                continue;
            }
            List<Player> alive = match.alive();
            if (alive.isEmpty()) {
                finish(match);
                continue;
            }
            if (!match.solo && alive.size() == 1) {
                match.endWith(alive.getFirst());
                continue;
            }
            for (Player player : List.copyOf(match.players.values())) {
                if (!arenas.isInArena(player) || !alive.contains(player)) returnPlayer(match, player);
            }
        }
        if (matches.isEmpty()) stopMonitor();
    }

    @Override
    public void leave(Player player) {
        for (Match match : List.copyOf(matches.values())) returnPlayer(match, player);
    }

    private void returnPlayer(Match match, Player player) {
        if (match.players.remove(player.getUniqueId()) == null) return;
        if (arenas.isInArena(player)) arenas.leaveArena(player);
        player.getInventory().clear();
        player.setGameMode(GameMode.ADVENTURE);
        player.setCollidable(true);
        match.finished.accept(player);
    }

    private void finish(Match match) {
        matches.remove(match.board);
        if (match.state().equals("RUNNING") && match.run != null) match.run.restorePlayzone();
        for (Player player : List.copyOf(match.players.values())) returnPlayer(match, player);
    }

    private void stopMonitor() {
        if (monitor == null) return;
        monitor.cancel();
        monitor = null;
    }

    @Override
    public void close() {
        for (Match match : List.copyOf(matches.values())) finish(match);
        stopMonitor();
    }

    private final class ArenaGeometry {
        private final Board board;

        private ArenaGeometry(Board board) {
            this.board = board;
        }

        private Location spawn() {
            return new Location(world, board.x + 0.5, FLOOR + 1, board.spawnZ + 0.5);
        }

        private Location lobby() {
            return new Location(world, board.x + 0.5, FLOOR + 12, -20.5, 0, 23);
        }

        private void installLobby() {
            for (int x = -7; x <= 7; x++) {
                for (int z = -23; z <= -19; z++) {
                    world.getBlockAt(board.x + x, FLOOR + 11, z).setType(Material.SMOOTH_QUARTZ, false);
                }
            }
        }

        private void restoreFloor() {
            switch (board.name) {
                case "hill_spleef" -> {
                    for (int x = -13; x <= 13; x++) {
                        for (int z = -13; z <= 13; z++) {
                            if (x * x + z * z <= 169) {
                                world.getBlockAt(board.x + x, FLOOR, z).setType(Material.SNOW_BLOCK, false);
                            }
                        }
                    }
                }
                case "hill_tnt_run" -> {
                    for (int y = FLOOR; y >= FLOOR - 12; y -= 6) {
                        for (int x = -11; x <= 11; x++) {
                            for (int z = -11; z <= 11; z++) {
                                if (Math.abs(x) + Math.abs(z) > 18) continue;
                                Material block = (x + z) % 2 == 0 ? Material.RED_WOOL : Material.BLUE_WOOL;
                                world.getBlockAt(board.x + x, y, z).setType(block, false);
                                world.getBlockAt(board.x + x, y - 1, z).setType(Material.AIR, false);
                            }
                        }
                    }
                }
                default -> { }
            }
        }
    }
}
