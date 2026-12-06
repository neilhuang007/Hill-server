package org.thehill.hill175.download;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.thehill.hill175.party.PartyService;
import org.thehill.hill175.party.PartyService.DownloadCampus;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

public final class PersonalCampusSnapshot implements StudentMapDownloadService.CampusSource {
    private static final Path VANILLA_OVERWORLD = Path.of("dimensions", "minecraft", "overworld");
    private static final List<String> REGION_STORES = List.of("region", "entities", "poi");
    private static final List<String> SAVED_DATA = List.of("world_gen_settings.dat", "game_rules.dat", "weather.dat", "world_border.dat", "world_clocks.dat");
    private static final Pattern MCA = Pattern.compile("r\\.-?\\d{1,10}\\.-?\\d{1,10}\\.mca");
    private static final Pattern MCC = Pattern.compile("c\\.-?\\d{1,10}\\.-?\\d{1,10}\\.mcc");
    private static final int MAX_FILES = 4096;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final long MAX_REGION_FILE = 128L * 1024 * 1024;
    private static final long MAX_SAVED_DATA = 2L * 1024 * 1024;
    private static final long FREE_RESERVE = 1024L * 1024 * 1024;
    private static final long MAX_SNAPSHOT_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long MAX_COPY_NANOS = Duration.ofSeconds(30).toNanos();
    /** Longest the game thread may spend copying when the file store has no Unix change times (development only). */
    private static final long MAX_GAME_THREAD_NANOS = Duration.ofSeconds(1).toNanos();
    private final PartyService parties;

    public PersonalCampusSnapshot(PartyService parties) {
        this.parties = Objects.requireNonNull(parties);
    }

    @Override
    public String ownedCampus(Player player) throws IOException {
        DownloadCampus campus = parties.ownedDownloadCampus(player);
        source(campus);
        return binding(campus);
    }

    @Override
    public StudentMapDownloadService.SnapshotCopy snapshot(Player player, String campus, Path emptyPrivateDirectory) throws IOException {
        return prepare(player, campus).copyInto(emptyPrivateDirectory);
    }

    /**
     * Game thread part: validates ownership, saves the world (needed so the files on disk are consistent) and reads
     * the world facts for level.dat. Everything that walks or copies files runs later in {@code copyInto}, on a
     * builder thread, except on file stores without Unix change times where the copy must stay on the game thread.
     */
    @Override
    public StudentMapDownloadService.SnapshotPlan prepare(Player player, String campus) throws IOException {
        DownloadCampus owned = parties.ownedDownloadCampus(player);
        if (!binding(owned).equals(campus)) throw new IOException("Your personal campus changed. Use /download again.");
        Path source = source(owned);
        boolean unixChangeTimes = Files.getFileStore(source).supportsFileAttributeView("unix");
        if (!unixChangeTimes && "Linux".equalsIgnoreCase(System.getProperty("os.name"))) {
            throw new IOException("Linux campus storage must provide Unix file change times.");
        }
        World world = owned.world();
        saveWorld(world);
        DownloadCampus saved = parties.ownedDownloadCampus(player);
        if (saved.world() != world || !binding(saved).equals(campus) || !source(saved).equals(source)) {
            throw new IOException("Your campus changed during the download snapshot. Use /download again.");
        }
        LevelFacts facts = LevelFacts.capture(world);
        if (unixChangeTimes) {
            return directory -> copyAsync(source, directory, facts);
        }
        return new StudentMapDownloadService.SnapshotPlan() {
            @Override public StudentMapDownloadService.SnapshotCopy copyInto(Path directory) throws IOException {
                return copyOnGameThread(source, directory, facts);
            }
            @Override public boolean needsGameThread() { return true; }
        };
    }

    private static void saveWorld(World world) throws IOException {
        boolean autoSave = world.isAutoSave();
        try {
            world.save(true);
        } catch (RuntimeException exception) {
            throw new IOException("Paper could not save your campus for download. Try again or contact staff.", exception);
        } finally {
            if (world.isAutoSave() != autoSave) world.setAutoSave(autoSave);
        }
    }

    private static Path checkedDestination(Path source, Path emptyPrivateDirectory) throws IOException {
        Path requestedDestination = emptyPrivateDirectory.toAbsolutePath().normalize();
        requireDirectory(requestedDestination);
        Path destination = requestedDestination.toRealPath();
        if (destination.startsWith(source) || source.startsWith(destination)) {
            throw new IOException("Snapshot storage must be separate from the live campus.");
        }
        try (var contents = Files.newDirectoryStream(destination)) {
            if (contents.iterator().hasNext()) throw new IOException("Snapshot storage must be empty.");
        }
        return destination;
    }

    /** Builder thread: inventory walk and level.dat now, the bulk file copy later in the returned step. */
    private static StudentMapDownloadService.SnapshotCopy copyAsync(Path source, Path emptyPrivateDirectory, LevelFacts facts) throws IOException {
        Path destination = checkedDestination(source, emptyPrivateDirectory);
        long expires = System.nanoTime() + MAX_SNAPSHOT_NANOS;
        Inventory inventory = inventory(source, expires, true);
        writeLevelData(destination.resolve("level.dat"), facts);
        checkTime(expires);
        return () -> copyInventory(inventory, destination, true, System.nanoTime() + MAX_COPY_NANOS);
    }

    /** Only for file stores without Unix change times (development machines). Bounded to a short stall. */
    private static StudentMapDownloadService.SnapshotCopy copyOnGameThread(Path source, Path emptyPrivateDirectory, LevelFacts facts) throws IOException {
        Path destination = checkedDestination(source, emptyPrivateDirectory);
        long expires = System.nanoTime() + MAX_GAME_THREAD_NANOS;
        Inventory inventory = inventory(source, expires, false);
        writeLevelData(destination.resolve("level.dat"), facts);
        checkTime(expires);
        return copyOnGameThreadWithoutUnixChangeTimes(inventory, destination, expires);
    }

    private static String binding(DownloadCampus campus) {
        try {
            String scope = "hill175/personal-campus/v1/" + campus.entryId() + "/" + campus.worldName() + "/" + campus.ownerKey();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Path source(DownloadCampus campus) throws IOException {
        List<World> worlds = Bukkit.getWorlds();
        if (worlds.isEmpty()) throw new IOException("The campus world storage is unavailable.");
        String primary = worlds.getFirst().getName();
        if (campus.worldName().equals(primary)) throw new IOException("The personal campus record is invalid.");
        Path container = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Path legacy = container.resolve(campus.worldName());
        Path migrated = container.resolve(primary).resolve("dimensions/minecraft").resolve(campus.worldName()).normalize();
        if (!migrated.startsWith(container)) throw new IOException("The campus world storage is invalid.");
        boolean hasLegacy = attributesIfPresent(legacy) != null;
        boolean hasMigrated = attributesIfPresent(migrated) != null;
        if (hasLegacy && hasMigrated) throw new IOException("Your campus has ambiguous saved locations. Ask staff for help.");
        if (!hasMigrated && !hasLegacy) {
            throw new IOException("Open your saved personal campus with /party home before downloading it.");
        }
        Path expected = hasMigrated ? migrated : legacy;
        if (!expected.equals(campus.world().getWorldFolder().toPath().toAbsolutePath().normalize())) {
            throw new IOException("Your campus is not at its expected saved location. Ask staff for help.");
        }
        Path actual = checkedChildDirectory(container, expected);
        checkedChildDirectory(actual, actual.resolve("region"));
        return actual;
    }

    private static Path checkedChildDirectory(Path parent, Path child) throws IOException {
        if (!child.startsWith(parent)) throw new IOException("Unsafe campus storage location.");
        Path physicalParent = parent.toRealPath();
        Path relative = parent.relativize(child);
        Path cursor = parent;
        for (Path part : relative) {
            cursor = cursor.resolve(part);
            requireDirectory(cursor);
        }
        Path physicalChild = child.toRealPath();
        if (!physicalChild.equals(physicalParent.resolve(relative))) throw new IOException("Linked campus directories are not supported.");
        return physicalChild;
    }

    private static void requireDirectory(Path directory) throws IOException {
        BasicFileAttributes attrs = attributesIfPresent(directory);
        if (attrs == null || !attrs.isDirectory() || attrs.isSymbolicLink()) throw new IOException("Missing or linked campus storage directory.");
    }

    private static BasicFileAttributes attributesIfPresent(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException ignored) {
            return null;
        }
    }

    private static Inventory inventory(Path root, long expires, boolean unixChangeTimes) throws IOException {
        var files = new ArrayList<SnapshotFile>();
        long bytes = 0;
        boolean hasTerrain = false;
        int seen = 0;
        for (String store : REGION_STORES) {
            checkTime(expires);
            Path directory = root.resolve(store);
            if (attributesIfPresent(directory) == null) continue;
            checkedChildDirectory(root, directory);
            Object parentKey = directoryKey(directory, unixChangeTimes);
            try (var entries = Files.newDirectoryStream(directory)) {
                for (Path entry : entries) {
                    checkTime(expires);
                    if (++seen > MAX_FILES) throw new IOException("Your personal campus has too many files for a safe online snapshot.");
                    String name = entry.getFileName().toString();
                    boolean anvil = MCA.matcher(name).matches();
                    if (!anvil && !MCC.matcher(name).matches()) continue;
                    SnapshotFile file = checkedFile(root, entry, parentKey, anvil ? 8192L : 1L, MAX_REGION_FILE, unixChangeTimes);
                    bytes = add(bytes, file, files);
                    hasTerrain |= anvil && store.equals("region");
                }
            }
        }
        if (!hasTerrain) throw new IOException("Your personal campus has no saved terrain. Ask staff for help.");
        Path data = root.resolve("data");
        Path vanilla = data.resolve("minecraft");
        if (attributesIfPresent(data) != null) checkedChildDirectory(root, data);
        boolean hasGenerator = false;
        if (attributesIfPresent(vanilla) != null) {
            checkedChildDirectory(root, vanilla);
            Object parentKey = directoryKey(vanilla, unixChangeTimes);
            for (String name : SAVED_DATA) {
                checkTime(expires);
                Path entry = vanilla.resolve(name);
                if (attributesIfPresent(entry) == null) continue;
                SnapshotFile file = checkedFile(root, entry, parentKey, 1L, MAX_SAVED_DATA, unixChangeTimes);
                bytes = add(bytes, file, files);
                hasGenerator |= name.equals("world_gen_settings.dat");
            }
        }
        if (!hasGenerator) throw new IOException("The saved campus has no Java world-generation metadata. Ask staff for help.");
        return new Inventory(List.copyOf(files), bytes);
    }

    private static Object directoryKey(Path directory, boolean requireFileKey) throws IOException {
        BasicFileAttributes attrs = attributesIfPresent(directory);
        if (attrs == null || !attrs.isDirectory() || attrs.isSymbolicLink() || (requireFileKey && attrs.fileKey() == null)
                || !directory.toRealPath().equals(directory)) throw new IOException("The campus has an unsafe world directory.");
        return attrs.fileKey();
    }

    private static SnapshotFile checkedFile(Path root, Path path, Object parentKey, long minimum, long maximum,
                                            boolean unixChangeTimes) throws IOException {
        FileStamp stamp = fileStamp(path, unixChangeTimes);
        if (stamp.size() < minimum || stamp.size() > maximum || !path.toRealPath().equals(path)) {
            throw new IOException("The campus contains an unsafe or oversized world file.");
        }
        return new SnapshotFile(path, root.relativize(path), parentKey, stamp);
    }

    private static FileStamp fileStamp(Path path, boolean unixChangeTimes) throws IOException {
        if (unixChangeTimes) {
            var attrs = Files.readAttributes(path, "unix:isRegularFile,isSymbolicLink,size,fileKey,lastModifiedTime,ctime", LinkOption.NOFOLLOW_LINKS);
            if (!Boolean.TRUE.equals(attrs.get("isRegularFile")) || !Boolean.FALSE.equals(attrs.get("isSymbolicLink"))
                    || !(attrs.get("size") instanceof Long size) || !(attrs.get("lastModifiedTime") instanceof FileTime mtime)
                    || !(attrs.get("ctime") instanceof FileTime ctime) || attrs.get("fileKey") == null) {
                throw new IOException("The campus world file has no reliable Unix change stamp.");
            }
            return new FileStamp(size, mtime, ctime, attrs.get("fileKey"));
        }
        BasicFileAttributes attrs = attributesIfPresent(path);
        if (attrs == null || !attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("The campus contains an unsafe world file.");
        return new FileStamp(attrs.size(), attrs.lastModifiedTime(), null, attrs.fileKey());
    }

    private static long add(long bytes, SnapshotFile file, List<SnapshotFile> files) throws IOException {
        bytes += file.stamp().size();
        if (bytes > MAX_BYTES || files.size() >= MAX_FILES) throw new IOException("Your personal campus is too large for a safe online snapshot.");
        files.add(file);
        return bytes;
    }

    private static void checkSpace(Path destination, long bytes) throws IOException {
        if (Files.getFileStore(destination).getUsableSpace() < bytes * 3 + FREE_RESERVE) {
            throw new IOException("There is not enough safe storage available for a campus download right now.");
        }
    }

    private static void checkTime(long expires) throws IOException {
        if (System.nanoTime() - expires >= 0 || Thread.currentThread().isInterrupted()) {
            throw new IOException("The campus snapshot could not finish within its copy budget. Try again.");
        }
    }

    private static StudentMapDownloadService.SnapshotCopy copyOnGameThreadWithoutUnixChangeTimes(
            Inventory inventory, Path destination, long expires) throws IOException {
        copyInventory(inventory, destination, false, expires);
        return () -> { };
    }

    private static void copyInventory(Inventory inventory, Path destination, boolean unixChangeTimes, long expires) throws IOException {
        if (!destination.toRealPath().equals(destination)) throw new IOException("The private snapshot directory changed.");
        checkSpace(destination, inventory.bytes());
        byte[] buffer = new byte[256 * 1024];
        Path overworld = destination.resolve(VANILLA_OVERWORLD);
        for (SnapshotFile file : inventory.files()) {
            checkTime(expires);
            Path output = overworld.resolve(file.relative());
            Files.createDirectories(output.getParent());
            verifyFile(file, unixChangeTimes);
            if (unixChangeTimes) copyFromSecureDirectory(file, output, buffer, expires);
            else try (var in = Files.newInputStream(file.source(), LinkOption.NOFOLLOW_LINKS)) {
                copyContents(in, output, file.stamp().size(), buffer, expires);
            }
            verifyFile(file, unixChangeTimes);
        }
    }

    private static void verifyFile(SnapshotFile file, boolean unixChangeTimes) throws IOException {
        if (!Objects.equals(directoryKey(file.source().getParent(), unixChangeTimes), file.parentKey())
                || !fileStamp(file.source(), unixChangeTimes).equals(file.stamp())) {
            throw new IOException("A saved campus file changed during the snapshot. Try again.");
        }
    }

    private static void copyFromSecureDirectory(SnapshotFile file, Path output, byte[] buffer, long expires) throws IOException {
        try (var entries = Files.newDirectoryStream(file.source().getParent())) {
            if (!(entries instanceof SecureDirectoryStream<Path> secure)) {
                throw new IOException("The campus file system cannot securely open saved region files.");
            }
            var dir = secure.getFileAttributeView(BasicFileAttributeView.class).readAttributes();
            if (!dir.isDirectory() || !file.parentKey().equals(dir.fileKey())) {
                throw new IOException("A campus world directory changed during the snapshot. Try again.");
            }
            Path name = file.source().getFileName();
            var attrs = secure.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
            if (!attrs.isRegularFile() || !file.stamp().fileKey().equals(attrs.fileKey())) {
                throw new IOException("A saved campus file changed during the snapshot. Try again.");
            }
            try (var in = Channels.newInputStream(secure.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
                copyContents(in, output, file.stamp().size(), buffer, expires);
            }
        }
    }

    private static void copyContents(InputStream in, Path output, long remaining, byte[] buffer, long expires) throws IOException {
        try (var out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            while (remaining > 0) {
                checkTime(expires);
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("A saved campus file changed during the snapshot.");
                out.write(buffer, 0, read);
                remaining -= read;
            }
            if (in.read() != -1) throw new IOException("A saved campus file changed during the snapshot.");
        }
    }

    /** World values that level.dat needs, read on the game thread so a builder thread never touches the live world. */
    private record LevelFacts(int dataVersion, String minecraftVersion, long fullTime, String difficulty,
                              int spawnX, int spawnY, int spawnZ, float spawnPitch, float spawnYaw) {
        @SuppressWarnings("deprecation")
        static LevelFacts capture(World world) {
            Location spawn = world.getSpawnLocation();
            return new LevelFacts(Bukkit.getUnsafe().getDataVersion(), Bukkit.getMinecraftVersion(), world.getFullTime(),
                    world.getDifficulty().name().toLowerCase(Locale.ROOT), spawn.getBlockX(), spawn.getBlockY(), spawn.getBlockZ(),
                    Location.normalizePitch(spawn.getPitch()), Location.normalizeYaw(spawn.getYaw()));
        }
    }

    private static void writeLevelData(Path target, LevelFacts facts) throws IOException {
        int version = facts.dataVersion();
        try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(target,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)))) {
            tag(out, 10, "");
            tag(out, 10, "Data");
            text(out, "LevelName", "Hill: Minecraft Edition Personal Campus");
            integer(out, "DataVersion", version);
            integer(out, "version", 19133);
            integer(out, "GameType", 1);
            tag(out, 1, "allowCommands"); out.writeByte(1);
            tag(out, 1, "initialized"); out.writeByte(1);
            tag(out, 4, "LastPlayed"); out.writeLong(System.currentTimeMillis());
            tag(out, 4, "Time"); out.writeLong(facts.fullTime());
            tag(out, 10, "Version");
            text(out, "Name", facts.minecraftVersion());
            text(out, "Series", "main");
            integer(out, "Id", version);
            tag(out, 1, "Snapshot"); out.writeByte(0);
            out.writeByte(0);
            tag(out, 10, "difficulty_settings");
            text(out, "difficulty", facts.difficulty());
            tag(out, 1, "locked"); out.writeByte(0);
            tag(out, 1, "hardcore"); out.writeByte(0);
            out.writeByte(0);
            tag(out, 10, "spawn");
            text(out, "dimension", "minecraft:overworld");
            tag(out, 11, "pos"); out.writeInt(3);
            out.writeInt(facts.spawnX()); out.writeInt(facts.spawnY()); out.writeInt(facts.spawnZ());
            tag(out, 5, "pitch"); out.writeFloat(facts.spawnPitch());
            tag(out, 5, "yaw"); out.writeFloat(facts.spawnYaw());
            out.writeByte(0);
            tag(out, 10, "DataPacks");
            tag(out, 9, "Enabled"); out.writeByte(8); out.writeInt(1); out.writeUTF("vanilla");
            tag(out, 9, "Disabled"); out.writeByte(8); out.writeInt(0);
            out.writeByte(0);
            out.writeByte(0);
            out.writeByte(0);
        }
    }

    private static void tag(DataOutputStream out, int type, String name) throws IOException {
        out.writeByte(type);
        out.writeUTF(name);
    }

    private static void text(DataOutputStream out, String name, String value) throws IOException {
        tag(out, 8, name);
        out.writeUTF(value);
    }

    private static void integer(DataOutputStream out, String name, int value) throws IOException {
        tag(out, 3, name);
        out.writeInt(value);
    }

    private record FileStamp(long size, FileTime mtime, FileTime ctime, Object fileKey) { }
    private record SnapshotFile(Path source, Path relative, Object parentKey, FileStamp stamp) { }
    private record Inventory(List<SnapshotFile> files, long bytes) { }
}
