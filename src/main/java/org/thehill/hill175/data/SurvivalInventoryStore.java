package org.thehill.hill175.data;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Survival inventories, resume intents and death markers.
 *
 * <p>Every value the server needs is kept in memory (loaded from disk at most once per player), so
 * reads never wait for IO after the first lookup. Writes are coalesced per file and performed by a
 * background writer in submission order. Call {@link #flush()} to wait for pending writes and
 * {@link #closeAll()} on plugin disable so nothing is lost at shutdown.
 */
public final class SurvivalInventoryStore {
    private static final String INVENTORY_DIRECTORY = "survival-inventories";
    private static final String RESUME_INTENT_DIRECTORY = "survival-resume-intent";
    private static final String DEATH_PENDING_DIRECTORY = "survival-death-pending";
    private static final String RESUME_INTENT_CONTENT = "version: 1\nactive: true\n";
    private static final String DEATH_PENDING_CONTENT = "version: 1\ndeath-pending: true\n";
    private static final int MAX_CACHED_STATES = 256;
    private static final long DEFAULT_COALESCE_MILLIS = 200L;
    private static final long DEFAULT_RETRY_MILLIS = 5_000L;
    private static final long DEFAULT_FLUSH_TIMEOUT_MILLIS = 10_000L;
    private static final Set<SurvivalInventoryStore> LIVE_STORES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** One queued change to a single file; applied on the writer thread. */
    @FunctionalInterface
    private interface FileChange {
        void apply(Path target) throws IOException;
    }

    private final Path inventoryDirectory;
    private final Path resumeIntentDirectory;
    private final Path deathPendingDirectory;
    private final Logger logger;
    private final long flushTimeoutMillis;
    private final CoalescingWriter<Path, FileChange> writer;
    private final Map<UUID, Optional<SurvivalPlayerState>> stateCache;
    private final Map<UUID, Boolean> activeCache = new HashMap<>();
    private final Map<UUID, Boolean> deathPendingCache = new HashMap<>();

    public SurvivalInventoryStore(File dataFolder, Logger logger) {
        this(
                dataFolderPath(dataFolder).resolve(INVENTORY_DIRECTORY),
                dataFolderPath(dataFolder).resolve(RESUME_INTENT_DIRECTORY),
                dataFolderPath(dataFolder).resolve(DEATH_PENDING_DIRECTORY),
                logger
        );
    }

    public SurvivalInventoryStore(Path inventoryDirectory, Logger logger) {
        this(
                inventoryDirectory,
                Objects.requireNonNull(inventoryDirectory, "inventoryDirectory").resolve(RESUME_INTENT_DIRECTORY),
                inventoryDirectory.resolve(DEATH_PENDING_DIRECTORY),
                logger
        );
    }

    SurvivalInventoryStore(
            Path inventoryDirectory,
            Path resumeIntentDirectory,
            Path deathPendingDirectory,
            Logger logger
    ) {
        this(inventoryDirectory, resumeIntentDirectory, deathPendingDirectory, logger,
                DEFAULT_COALESCE_MILLIS, DEFAULT_RETRY_MILLIS, DEFAULT_FLUSH_TIMEOUT_MILLIS);
    }

    SurvivalInventoryStore(
            Path inventoryDirectory,
            Path resumeIntentDirectory,
            Path deathPendingDirectory,
            Logger logger,
            long coalesceMillis,
            long retryMillis,
            long flushTimeoutMillis
    ) {
        this.inventoryDirectory = Objects.requireNonNull(inventoryDirectory, "inventoryDirectory");
        this.resumeIntentDirectory = Objects.requireNonNull(resumeIntentDirectory, "resumeIntentDirectory");
        this.deathPendingDirectory = Objects.requireNonNull(deathPendingDirectory, "deathPendingDirectory");
        this.logger = logger == null ? Logger.getAnonymousLogger() : logger;
        this.flushTimeoutMillis = flushTimeoutMillis;
        this.writer = new CoalescingWriter<>("Hill175-SurvivalWriter", this.logger,
                (target, change) -> change.apply(target), coalesceMillis, retryMillis);
        this.stateCache = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<UUID, Optional<SurvivalPlayerState>> eldest) {
                return size() > MAX_CACHED_STATES && !writer.hasUnwritten(playerFile(eldest.getKey()));
            }
        };
        LIVE_STORES.add(this);
    }

    public synchronized void save(Player player) {
        save(player.getUniqueId(), SurvivalPlayerState.capture(player));
    }

    public synchronized void saveAfterDeath(Player player) {
        save(player.getUniqueId(), SurvivalPlayerState.captureAfterDeath(player));
    }

    public synchronized void save(UUID playerId, SurvivalPlayerState state) {
        Objects.requireNonNull(state, "state");
        stateCache.put(playerId, Optional.of(state));
        // Item serialization uses the server's registries, so it stays on the calling (game) thread;
        // only the file write is handed to the background writer.
        String yaml = state.toYaml().saveToString();
        writer.submit(playerFile(playerId), target -> writeAtomically(target, yaml));
    }

    public synchronized void markActive(UUID playerId) {
        activeCache.put(playerId, Boolean.TRUE);
        writer.submit(resumeIntentFile(playerId), target -> writeAtomically(target, RESUME_INTENT_CONTENT));
    }

    public synchronized void markInactive(UUID playerId) {
        activeCache.put(playerId, Boolean.FALSE);
        writer.submit(resumeIntentFile(playerId), Files::deleteIfExists);
    }

    public synchronized boolean isActive(UUID playerId) {
        return activeCache.computeIfAbsent(playerId, id -> Files.isRegularFile(resumeIntentFile(id)));
    }

    public synchronized void markDeathPending(UUID playerId) {
        deathPendingCache.put(playerId, Boolean.TRUE);
        writer.submit(deathPendingFile(playerId), target -> writeAtomically(target, DEATH_PENDING_CONTENT));
    }

    public synchronized void clearDeathPending(UUID playerId) {
        deathPendingCache.put(playerId, Boolean.FALSE);
        writer.submit(deathPendingFile(playerId), Files::deleteIfExists);
    }

    public synchronized boolean isDeathPending(UUID playerId) {
        return deathPendingCache.computeIfAbsent(playerId, id -> Files.isRegularFile(deathPendingFile(id)));
    }

    public synchronized void restore(Player player) {
        load(player.getUniqueId()).orElseGet(SurvivalPlayerState::firstEntryDefaults).applyTo(player);
    }

    public synchronized Optional<SurvivalPlayerState> load(UUID playerId) {
        Optional<SurvivalPlayerState> cached = stateCache.get(playerId);
        if (cached != null) {
            return cached;
        }
        Optional<SurvivalPlayerState> loaded = readFromDisk(playerId);
        stateCache.put(playerId, loaded);
        return loaded;
    }

    /** Blocks (bounded) until every queued write has reached the disk. Returns false if a write failed or timed out. */
    public boolean flush() {
        return writer.flush(flushTimeoutMillis);
    }

    /** Flushes and stops the background writer; later changes are written synchronously. */
    public void close() {
        if (!writer.close(flushTimeoutMillis)) {
            logger.severe("Survival inventory data may not have been fully saved at shutdown.");
        }
    }

    /** Closes every live store. Called from plugin disable so queued survival writes are not lost. */
    public static void closeAll() {
        for (SurvivalInventoryStore store : new ArrayList<>(LIVE_STORES)) {
            store.close();
        }
    }

    long completedWrites() {
        return writer.completedWrites();
    }

    private Optional<SurvivalPlayerState> readFromDisk(UUID playerId) {
        Path file = playerFile(playerId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | InvalidConfigurationException exception) {
            logger.log(Level.WARNING, "Ignoring corrupt survival inventory file for " + playerId + ": " + file, exception);
            return Optional.empty();
        }
        Optional<SurvivalPlayerState> state = SurvivalPlayerState.fromYaml(yaml);
        if (state.isEmpty()) {
            logger.warning("Ignoring invalid survival inventory file for " + playerId + ": " + file);
        }
        return state;
    }

    private void writeAtomically(Path target, String content) throws IOException {
        Path temp = null;
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            temp = Files.createTempFile(parent, target.getFileName() + "-", ".tmp");
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            removeTemporary(temp);
        }
    }

    private void removeTemporary(Path temp) {
        if (temp == null) {
            return;
        }
        try {
            Files.deleteIfExists(temp);
        } catch (IOException exception) {
            logger.log(Level.WARNING, "Could not remove temporary survival persistence file " + temp, exception);
        }
    }

    private Path playerFile(UUID playerId) {
        return inventoryDirectory.resolve(Objects.requireNonNull(playerId, "playerId") + ".yml");
    }

    private Path resumeIntentFile(UUID playerId) {
        return resumeIntentDirectory.resolve(Objects.requireNonNull(playerId, "playerId") + ".yml");
    }

    private Path deathPendingFile(UUID playerId) {
        return deathPendingDirectory.resolve(Objects.requireNonNull(playerId, "playerId") + ".yml");
    }

    private static Path dataFolderPath(File dataFolder) {
        return Objects.requireNonNull(dataFolder, "dataFolder").toPath();
    }
}
