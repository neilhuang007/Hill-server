package org.thehill.hill175.replay;

import io.papermc.paper.math.Position;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

/**
 * One private void world shared by every replay viewer for the life of the plugin. Each scene is generated in its
 * own band of chunk columns that is never reused, so opening, switching and closing replays never creates or unloads
 * a world on the server thread. Viewers in different bands are far beyond each other's view and tracking range.
 */
final class ReplayWorld implements AutoCloseable {
    static final String PREFIX = "hill_replay_";
    private static final String MARKER = ".hill175-build-replay";
    /** Empty columns between bands: wider than view distance, generation neighbours and the replay travel radius. */
    private static final int GAP_CHUNKS = 32;
    private static final int LIMIT_CHUNKS = 29_000_000 >> 4;
    /** About 520,000 blocks: no campus scene comes close, and one recording can never use up the world. */
    private static final int MAX_BAND_CHUNKS = 32_768;
    private final JavaPlugin plugin;
    private final ReplayTerrain.BandGenerator generator;
    private final Map<Long, Integer> tickets = new HashMap<>();
    private World world;
    private Path folder;
    private int nextChunkX = GAP_CHUNKS;
    private int openScenes;
    private boolean closed;

    ReplayWorld(JavaPlugin plugin) {
        this.plugin = plugin;
        this.generator = ReplayTerrain.generator(plugin);
    }

    /** Removes worlds left by an earlier run, then creates the shared world so the first replay does not wait for it. */
    void start(boolean create) {
        cleanup();
        if (!create) return;
        try {
            world();
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "The replay world could not be prepared; it will be retried when a replay opens.", failure);
        }
    }

    boolean is(World candidate) { return world != null && world.equals(candidate); }

    /** Maps one recorded scene into a fresh band. Its chunks generate asynchronously when something loads them. */
    Scene open(BuildTape.Segment segment, long time) throws IOException {
        World target = world();
        if (Files.getFileStore(folder).getUsableSpace() < ReplayStorage.minimumFreeBytes(plugin) + (8L << 20)) {
            throw new ReplayStorage.Full("There is not enough free disk space to open a replay safely. Please ask an operator to free space.");
        }
        long width = (long) segment.maxChunkX() - segment.minChunkX() + 1;
        if (width > MAX_BAND_CHUNKS) {
            throw new ReplayStorage.Full("This part of the recording covers too much of its world to replay. Try another part.");
        }
        if (nextChunkX + width + GAP_CHUNKS > LIMIT_CHUNKS) {
            // Bands are never reused in a world, so start a fresh one once nobody is watching.
            if (openScenes > 0 || !recycle()) {
                throw new ReplayStorage.Full("The replay viewer is busy. Try again after the other replays close.");
            }
            target = world();
        }
        ReplayTerrain.Band band = generator.add(segment, time, nextChunkX);
        nextChunkX = band.end + GAP_CHUNKS;
        openScenes++;
        return new Scene(this, target, segment, band, segment.editCountAt(time));
    }

    /** Unloads and deletes the idle shared world so the next call to {@link #world()} creates an empty one. */
    private boolean recycle() {
        World loaded = world;
        if (loaded == null) return true;
        if (!loaded.getPlayers().isEmpty() || !Bukkit.unloadWorld(loaded, false)) return false;
        world = null;
        generator.clear();
        tickets.clear();
        nextChunkX = GAP_CHUNKS;
        Path removed = folder;
        Runnable delete = () -> {
            try { deleteOwned(removed); }
            catch (IOException error) { plugin.getLogger().log(Level.WARNING, "Could not remove the replay world " + removed, error); }
        };
        if (plugin.isEnabled()) Bukkit.getScheduler().runTaskAsynchronously(plugin, delete); else delete.run();
        return true;
    }

    /** Reference-counted plugin chunk tickets: the chunk loads asynchronously and stays loaded until released. */
    void retain(int chunkX, int chunkZ) {
        if (world == null) return;
        if (tickets.merge(BuildTape.chunkKey(chunkX, chunkZ), 1, Integer::sum) == 1) world.addPluginChunkTicket(chunkX, chunkZ, plugin);
    }

    void release(int chunkX, int chunkZ) {
        if (world == null) return;
        long key = BuildTape.chunkKey(chunkX, chunkZ);
        Integer count = tickets.get(key);
        if (count == null) return;
        if (count > 1) {
            tickets.put(key, count - 1);
            return;
        }
        tickets.remove(key);
        if (plugin.isEnabled()) world.removePluginChunkTicket(chunkX, chunkZ, plugin);
    }

    private World world() throws IOException {
        if (closed) throw new IOException("Replays are stopping.");
        if (world != null) return world;
        String name = PREFIX + UUID.randomUUID().toString().replace("-", "");
        Path dimensions = root(plugin);
        Files.createDirectories(dimensions);
        Path created = dimensions.resolve(name);
        if (Files.getFileStore(dimensions).getUsableSpace() < ReplayStorage.minimumFreeBytes(plugin) + (8L << 20)) {
            throw new ReplayStorage.Full("There is not enough free disk space to open a replay world safely. Please ask an operator to free space.");
        }
        Files.createDirectory(created);
        Files.writeString(created.resolve(MARKER), name);
        World loaded = WorldCreator.name(name).generateStructures(false).generator(generator)
                .forcedSpawnPosition(Position.block(0, 64, 0), 0, 0)
                .createWorld();
        if (loaded == null) throw new IOException("Could not create the private replay world.");
        if (!loaded.getWorldFolder().toPath().toAbsolutePath().normalize().equals(created)) {
            Bukkit.unloadWorld(loaded, false);
            throw new IOException("Unexpected replay world folder.");
        }
        loaded.setAutoSave(false);
        loaded.setPVP(false);
        loaded.setDifficulty(Difficulty.PEACEFUL);
        loaded.setViewDistance(4);
        loaded.setSimulationDistance(2);
        loaded.setTime(6000);
        loaded.setStorm(false);
        loaded.setGameRule(GameRules.SPAWN_MOBS, false);
        loaded.setGameRule(GameRules.SPAWNER_BLOCKS_WORK, false);
        loaded.setGameRule(GameRules.ADVANCE_TIME, false);
        loaded.setGameRule(GameRules.ADVANCE_WEATHER, false);
        loaded.setGameRule(GameRules.TNT_EXPLODES, false);
        loaded.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        loaded.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world = loaded;
        folder = created;
        return loaded;
    }

    private static Path root(JavaPlugin plugin) {
        return plugin.getServer().getWorldContainer().toPath().toAbsolutePath().normalize()
                .resolve(Bukkit.getWorlds().getFirst().getName()).resolve("dimensions/minecraft");
    }

    private void cleanup() {
        Path root = root(plugin);
        try {
            Files.createDirectories(root);
            try (var folders = Files.newDirectoryStream(root, PREFIX + "*")) {
                for (Path candidate : folders) if (Bukkit.getWorld(candidate.getFileName().toString()) == null) deleteOwned(candidate);
            }
        } catch (IOException error) { plugin.getLogger().log(Level.WARNING, "Could not clean abandoned build replay worlds.", error); }
    }

    private static void deleteOwned(Path folder) throws IOException {
        String name = folder.getFileName().toString();
        Path marker = folder.resolve(MARKER);
        if (!name.matches(PREFIX + "[a-f0-9]{32}") || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || !name.equals(Files.readString(marker))) return;
        try (var files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    /** Called after every viewer has left. The folder is deleted now, or by the next startup's cleanup. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        generator.clear();
        tickets.clear();
        World loaded = world;
        world = null;
        if (loaded == null) return;
        if (!loaded.getPlayers().isEmpty() || !Bukkit.unloadWorld(loaded, false)) {
            plugin.getLogger().warning("The replay world is still in use; it will be removed at the next startup.");
            return;
        }
        try { deleteOwned(folder); }
        catch (IOException error) { plugin.getLogger().log(Level.WARNING, "Could not remove the replay world " + folder, error); }
    }

    /** A recorded scene placed in its band; source coordinates map to world coordinates by a whole-chunk x offset. */
    static final class Scene implements AutoCloseable {
        private final ReplayWorld owner;
        private final World world;
        private final BuildTape.Segment segment;
        private final ReplayTerrain.Band band;
        private final int generatedAt;
        private boolean closed;

        private Scene(ReplayWorld owner, World world, BuildTape.Segment segment, ReplayTerrain.Band band, int generatedAt) {
            this.owner = owner;
            this.world = world;
            this.segment = segment;
            this.band = band;
            this.generatedAt = generatedAt;
        }

        World world() { return world; }
        BuildTape.Segment segment() { return segment; }
        /** Edits already in the generated chunks: the edit count at the time the scene was opened. */
        int generatedAt() { return generatedAt; }
        int offsetBlocks() { return band.offset << 4; }
        int worldChunkX(int sourceChunkX) { return sourceChunkX + band.offset; }
        int sourceChunkX(int worldChunkX) { return worldChunkX - band.offset; }
        boolean containsChunk(int worldChunkX) { return worldChunkX >= band.start && worldChunkX < band.end; }

        @Override public void close() {
            if (closed) return;
            closed = true;
            owner.generator.remove(band);
            owner.openScenes--;
        }
    }
}
