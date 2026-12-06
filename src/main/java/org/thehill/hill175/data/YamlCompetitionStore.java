package org.thehill.hill175.data;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.thehill.hill175.model.Account;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.CameraPose;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Base64;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Competition data held in memory (authoritative, read immediately) and persisted to one YAML file.
 *
 * <p>Mutations only take a cheap immutable snapshot under the store lock and hand it to a single
 * background writer, which coalesces bursts and writes only the newest snapshot (temp file plus
 * atomic move). The main thread never serializes or touches the disk after startup. Use
 * {@link #flushNow()} or {@link #close()} when the data must be on disk before continuing.
 */
public final class YamlCompetitionStore implements CompetitionStore {
    private static final int MAX_CONNECTION_AUDIT = 20_000;
    private static final long DEFAULT_COALESCE_MILLIS = 500L;
    private static final long DEFAULT_RETRY_MILLIS = 5_000L;
    private static final long DEFAULT_FLUSH_TIMEOUT_MILLIS = 10_000L;

    private record CameraState(int slot, CameraPose pose) {
    }

    private record EntryState(
            UUID id,
            Category category,
            List<String> members,
            String worldName,
            int allocationIndex,
            String title,
            String description,
            String selectedBuildingId,
            boolean submitted,
            Instant submittedAt,
            BuildRegion region,
            List<BuildRegion> editableRegions,
            List<CameraState> cameras
    ) {
        static EntryState capture(Entry entry) {
            List<CameraState> cameras = new ArrayList<>(Entry.MAX_CAMERA_SLOTS);
            for (int slot : entry.savedCameraSlots()) {
                entry.cameraPose(slot).ifPresent(pose -> cameras.add(new CameraState(slot, pose)));
            }
            return new EntryState(
                    entry.id(),
                    entry.category(),
                    new ArrayList<>(entry.members()),
                    entry.worldName(),
                    entry.allocationIndex(),
                    entry.title(),
                    entry.description(),
                    entry.selectedBuildingId(),
                    entry.submitted(),
                    entry.submittedAt(),
                    entry.region(),
                    List.copyOf(entry.editableRegions()),
                    cameras
            );
        }
    }

    /** Immutable point-in-time copy. Accounts, regions and poses are records; audit rows are never mutated. */
    private record Snapshot(
            List<Account> accounts,
            List<EntryState> entries,
            Map<Category, Integer> allocationCounters,
            List<Map<String, Object>> connectionAudit
    ) {
    }

    private final File file;
    private final Logger logger;
    private final long flushTimeoutMillis;
    private final CoalescingWriter<Path, Snapshot> writer;
    private final Map<String, Account> accounts = new LinkedHashMap<>();
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final Map<Category, Integer> allocationCounters = new EnumMap<>(Category.class);
    private final ArrayDeque<Map<String, Object>> connectionAudit = new ArrayDeque<>();

    public YamlCompetitionStore(File dataFolder, Logger logger) {
        this(dataFolder, logger, DEFAULT_COALESCE_MILLIS, DEFAULT_RETRY_MILLIS, DEFAULT_FLUSH_TIMEOUT_MILLIS);
    }

    YamlCompetitionStore(File dataFolder, Logger logger, long coalesceMillis, long retryMillis, long flushTimeoutMillis) {
        this.file = new File(dataFolder, "competition-data.yml");
        this.logger = logger;
        this.flushTimeoutMillis = flushTimeoutMillis;
        this.writer = new CoalescingWriter<>("Hill175-CompetitionWriter", logger, this::persist, coalesceMillis, retryMillis);
        load();
    }

    @Override
    public synchronized Optional<Account> account(String nicknameKey) {
        return Optional.ofNullable(accounts.get(nicknameKey));
    }

    @Override
    public synchronized void saveAccount(Account account) {
        accounts.put(account.nicknameKey(), account);
        flush();
    }

    @Override
    public synchronized Optional<Entry> entry(UUID id) {
        return Optional.ofNullable(entries.get(id));
    }

    @Override
    public synchronized Collection<Entry> entries() {
        return new ArrayList<>(entries.values());
    }

    @Override
    public synchronized void saveEntry(Entry entry) {
        entries.put(entry.id(), entry);
        flush();
    }

    @Override
    public synchronized void deleteEntry(UUID id) {
        entries.remove(id);
        flush();
    }

    @Override
    public synchronized int nextAllocation(Category category) {
        int next = allocationCounters.getOrDefault(category, 0);
        allocationCounters.put(category, next + 1);
        flush();
        return next;
    }

    @Override
    public synchronized void recordConnection(String nicknameKey, String address, String event) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("nickname-key", nicknameKey);
        record.put("address", address);
        record.put("event", event);
        record.put("at", Instant.now().toString());
        connectionAudit.addLast(record);
        if (connectionAudit.size() > MAX_CONNECTION_AUDIT) {
            connectionAudit.removeFirst();
        }
        flush();
    }

    /** Snapshots the in-memory state and queues it for the background writer. Never touches the disk. */
    @Override
    public synchronized void flush() {
        writer.submit(file.toPath(), snapshot());
    }

    /** Queues the current state and waits (bounded) for the writer to put it on disk. */
    @Override
    public boolean flushNow() {
        flush();
        boolean isPersisted = writer.flush(flushTimeoutMillis);
        if (!isPersisted) {
            logger.severe("Competition data was not confirmed on disk within " + flushTimeoutMillis + " ms.");
        }
        return isPersisted;
    }

    /** Final blocking save. Flushes later requests synchronously on the calling thread. */
    @Override
    public void close() {
        flush();
        if (!writer.close(flushTimeoutMillis)) {
            logger.severe("Competition data may not have been fully saved at shutdown.");
        }
    }

    long completedWrites() {
        return writer.completedWrites();
    }

    private Snapshot snapshot() {
        List<EntryState> entryStates = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) {
            entryStates.add(EntryState.capture(entry));
        }
        return new Snapshot(
                new ArrayList<>(accounts.values()),
                entryStates,
                new EnumMap<>(allocationCounters),
                new ArrayList<>(connectionAudit)
        );
    }

    private void persist(Path target, Snapshot snapshot) throws IOException {
        String content = serialize(snapshot).saveToString();
        Path parent = target.getParent();
        Files.createDirectories(parent);
        Path temporary = parent.resolve(target.getFileName() + ".tmp");
        writeDurably(temporary, content);
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicMoveFailure) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeDurably(Path temporary, String content) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
        try (FileChannel channel = FileChannel.open(temporary,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
    }

    private static YamlConfiguration serialize(Snapshot snapshot) {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Account account : snapshot.accounts()) {
            writeAccount(yaml, account);
        }
        for (EntryState entry : snapshot.entries()) {
            writeEntry(yaml, entry);
        }
        for (Map.Entry<Category, Integer> counter : snapshot.allocationCounters().entrySet()) {
            yaml.set("allocation-counters." + counter.getKey().name(), counter.getValue());
        }
        yaml.set("connection-audit", snapshot.connectionAudit());
        return yaml;
    }

    private static void writeAccount(YamlConfiguration yaml, Account account) {
        String path = "accounts." + accountStorageKey(account.nicknameKey());
        yaml.set(path + ".nickname-key", account.nicknameKey());
        yaml.set(path + ".nickname", account.nickname());
        yaml.set(path + ".school-identity", account.schoolIdentity());
        yaml.set(path + ".display-name", account.displayName());
        yaml.set(path + ".password-salt", account.passwordSalt());
        yaml.set(path + ".password-hash", account.passwordHash());
        yaml.set(path + ".password-iterations", account.passwordIterations());
        yaml.set(path + ".registered-at", account.registeredAt().toString());
    }

    private static void writeEntry(YamlConfiguration yaml, EntryState entry) {
        String path = "entries." + entry.id();
        yaml.set(path + ".category", entry.category().name());
        yaml.set(path + ".members", entry.members());
        yaml.set(path + ".world", entry.worldName());
        yaml.set(path + ".allocation-index", entry.allocationIndex());
        yaml.set(path + ".title", entry.title());
        yaml.set(path + ".description", entry.description());
        yaml.set(path + ".selected-building-id", entry.selectedBuildingId());
        yaml.set(path + ".submitted", entry.submitted());
        yaml.set(path + ".submitted-at", entry.submittedAt() == null ? null : entry.submittedAt().toString());
        writeRegion(yaml, path + ".region", entry.region());
        for (int index = 0; index < entry.editableRegions().size(); index++) {
            writeRegion(yaml, path + ".editable-regions." + index, entry.editableRegions().get(index));
        }
        for (CameraState camera : entry.cameras()) {
            writeCamera(yaml, path + ".cameras." + (camera.slot() - 1), camera.pose());
        }
    }

    private static String accountStorageKey(String nicknameKey) {
        // Dots are YAML path separators. Keep existing Java keys readable and
        // encode other names in a disjoint namespace, retaining the original key.
        return nicknameKey.matches("[A-Za-z0-9_]+") ? nicknameKey
                : "~" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(nicknameKey.getBytes(StandardCharsets.UTF_8));
    }

    private void load() {
        if (!file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection accountSection = yaml.getConfigurationSection("accounts");
        if (accountSection != null) {
            for (String storageKey : accountSection.getKeys(false)) {
                String path = "accounts." + storageKey;
                String nicknameKey = yaml.getString(path + ".nickname-key", storageKey);
                Account account = new Account(
                        nicknameKey,
                        yaml.getString(path + ".nickname", nicknameKey),
                        yaml.getString(path + ".school-identity", "stub:" + nicknameKey),
                        yaml.getString(path + ".display-name", nicknameKey),
                        yaml.getString(path + ".password-salt", ""),
                        yaml.getString(path + ".password-hash", ""),
                        yaml.getInt(path + ".password-iterations", 310_000),
                        parseInstant(yaml.getString(path + ".registered-at"))
                );
                accounts.put(nicknameKey, account);
            }
        }

        ConfigurationSection entrySection = yaml.getConfigurationSection("entries");
        if (entrySection != null) {
            for (String rawId : entrySection.getKeys(false)) {
                try {
                    UUID id = UUID.fromString(rawId);
                    String path = "entries." + rawId;
                    Category category = Category.valueOf(yaml.getString(path + ".category", "JOURNEY"));
                    Set<String> members = new LinkedHashSet<>(yaml.getStringList(path + ".members"));
                    BuildRegion region = readRegion(yaml, path + ".region");
                    Entry entry = new Entry(
                            id,
                            category,
                            members,
                            yaml.getString(path + ".world", region.worldName()),
                            region,
                            yaml.getInt(path + ".allocation-index")
                    );
                    entry.title(yaml.getString(path + ".title", ""));
                    entry.description(yaml.getString(path + ".description", ""));
                    entry.selectedBuildingId(yaml.getString(path + ".selected-building-id", ""));
                    ConfigurationSection editable = yaml.getConfigurationSection(path + ".editable-regions");
                    if (editable != null) {
                        List<BuildRegion> parts = new ArrayList<>();
                        for (String key : editable.getKeys(false)) parts.add(readRegion(yaml, path + ".editable-regions." + key));
                        entry.editableRegions(parts);
                    } else if (entry.selectedBuildingId().startsWith("area-")) {
                        throw new IllegalStateException("An area entry is missing its saved edit boundaries: " + id);
                    }
                    ConfigurationSection cameras = yaml.getConfigurationSection(path + ".cameras");
                    if (cameras != null) {
                        for (String key : cameras.getKeys(false)) {
                            try {
                                int slot = Integer.parseInt(key) + 1;
                                if (!entry.setCameraPose(slot, readCamera(yaml, path + ".cameras." + key))) {
                                    logger.warning("Skipping out-of-range camera slot " + key + " for entry " + rawId);
                                }
                            } catch (NumberFormatException exception) {
                                logger.warning("Skipping malformed camera slot " + key + " for entry " + rawId);
                            }
                        }
                    }
                    if (yaml.getBoolean(path + ".submitted")) {
                        entry.submit(parseInstant(yaml.getString(path + ".submitted-at")));
                    }
                    entries.put(id, entry);
                } catch (IllegalArgumentException exception) {
                    logger.log(Level.WARNING, "Skipping malformed entry " + rawId, exception);
                }
            }
        }

        ConfigurationSection counters = yaml.getConfigurationSection("allocation-counters");
        if (counters != null) {
            for (Category category : Category.values()) {
                allocationCounters.put(category, counters.getInt(category.name(), 0));
            }
        }
        for (Map<?, ?> rawRecord : yaml.getMapList("connection-audit")) {
            Map<String, Object> record = new LinkedHashMap<>();
            rawRecord.forEach((key, value) -> record.put(String.valueOf(key), value));
            connectionAudit.addLast(record);
        }
    }

    private static void writeRegion(YamlConfiguration yaml, String path, BuildRegion region) {
        yaml.set(path + ".world", region.worldName());
        yaml.set(path + ".min-x", region.minX());
        yaml.set(path + ".min-y", region.minY());
        yaml.set(path + ".min-z", region.minZ());
        yaml.set(path + ".max-x", region.maxX());
        yaml.set(path + ".max-y", region.maxY());
        yaml.set(path + ".max-z", region.maxZ());
    }

    private static BuildRegion readRegion(YamlConfiguration yaml, String path) {
        return new BuildRegion(
                yaml.getString(path + ".world", "hill_journey"),
                yaml.getInt(path + ".min-x"),
                yaml.getInt(path + ".min-y"),
                yaml.getInt(path + ".min-z"),
                yaml.getInt(path + ".max-x"),
                yaml.getInt(path + ".max-y"),
                yaml.getInt(path + ".max-z")
        );
    }

    private static void writeCamera(YamlConfiguration yaml, String path, CameraPose pose) {
        yaml.set(path + ".world", pose.worldName());
        yaml.set(path + ".x", pose.x());
        yaml.set(path + ".y", pose.y());
        yaml.set(path + ".z", pose.z());
        yaml.set(path + ".yaw", pose.yaw());
        yaml.set(path + ".pitch", pose.pitch());
    }

    private static CameraPose readCamera(YamlConfiguration yaml, String path) {
        return new CameraPose(
                yaml.getString(path + ".world", "hill_journey"),
                yaml.getDouble(path + ".x"),
                yaml.getDouble(path + ".y"),
                yaml.getDouble(path + ".z"),
                (float) yaml.getDouble(path + ".yaw"),
                (float) yaml.getDouble(path + ".pitch")
        );
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return Instant.now();
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ignored) {
            return Instant.now();
        }
    }
}
