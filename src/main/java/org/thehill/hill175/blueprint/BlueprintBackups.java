package org.thehill.hill175.blueprint;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class BlueprintBackups {
    /** What a backup will copy, collected on the server thread right after the blueprint was saved. */
    record Prepared(Path world, Map<String, Path> sources) { }

    private final JavaPlugin plugin;
    private final BlueprintBackupStore snapshots;

    public BlueprintBackups(JavaPlugin plugin) throws IOException {
        this.plugin = plugin;
        snapshots = new BlueprintBackupStore(plugin.getServer().getWorldContainer().toPath().resolve("blueprint-backups"));
    }

    /**
     * Saves the blueprint and lists what must be copied. This is the only part of a backup that needs the server
     * thread; the caller must keep the blueprint from changing until {@link #capture(Prepared, String, BlueprintBackupStore.Guard)} returns.
     */
    Prepared prepare(World blueprint) throws IOException {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Backups require the server thread.");
        blueprint.save(true);
        Map<String, Path> sources = new LinkedHashMap<>();
        Path actualWorld = blueprint.getWorldFolder().toPath();
        BlueprintWorldFiles.validateWorld(actualWorld);
        sources.put(BlueprintBackupStore.CANONICAL, actualWorld);
        Path state = plugin.getDataFolder().toPath().resolve("blueprint");
        for (String name : List.of("current.properties", "branches", "submissions", "operations", "submission-baselines")) {
            Path source = state.resolve(name);
            if (Files.exists(source)) sources.put(name, source);
        }
        return new Prepared(actualWorld, sources);
    }

    /** Copies, checksums and verifies the prepared sources. Safe on a worker thread; this is the slow part. */
    String capture(Prepared prepared, String reason, BlueprintBackupStore.Guard guard) throws IOException {
        long started = System.nanoTime();
        String id = snapshots.capture(prepared.sources(), reason, guard);
        plugin.getLogger().info("Blueprint-only recovery snapshot " + id + " completed in "
                + ((System.nanoTime() - started) / 1_000_000) + " ms. Canonical source: " + prepared.world());
        return id;
    }

    /** Both parts at once, on the server thread. Only for shutdown and recovery, where nobody is waiting. */
    public String capture(World blueprint, String reason) throws IOException {
        return capture(prepare(blueprint), reason, BlueprintBackupStore.Guard.NONE);
    }

    public List<String> list() throws IOException { return snapshots.list(); }
}
