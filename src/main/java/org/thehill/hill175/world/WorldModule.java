package org.thehill.hill175.world;

import io.papermc.paper.math.Position;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.CameraPose;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;
import org.thehill.hill175.world.AsyncChunks.ChunkAccess;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class WorldModule {
    public static final int BUILD_BASE_Y = 64;
    /** People worlds are plain overworlds; their build region is known before the world is opened. */
    private static final int PEOPLE_WORLD_MIN_HEIGHT = -64;
    private static final int PEOPLE_WORLD_MAX_HEIGHT = 320;
    private static final int PLOTS_PER_ROW = 10;
    private static final long WORLD_IO_SHUTDOWN_WAIT_MILLIS = 5_000L;
    private static final String PEOPLE_READY_MARKER = ".hill175-people-ready";
    private static final String PEOPLE_COPY_SUFFIX = "_copying";
    private static final String GENERATED_READY_MARKER = "generated";
    private static final String PEOPLE_TEMPLATE_BUILD_WORLD = "hill_people_template_build";
    private static final DateTimeFormatter REPLACED_WORLD_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final JavaPlugin plugin;
    private final WorldIo io;
    private final MainThread mainThread;
    private final VoidChunkGenerator voidGenerator = new VoidChunkGenerator();
    private final long survivalSeed;
    private final Map<UUID, ResetOperation> resetOperations = new HashMap<>();
    private final Set<String> readyPeopleWorlds = new HashSet<>();
    private final Map<String, List<Runnable>> waitingPeopleWorldCallbacks = new HashMap<>();
    private final Map<String, List<Consumer<RuntimeException>>> waitingPeopleWorldFailures = new HashMap<>();
    private final Map<String, PeopleCreation> peopleCreations = new HashMap<>();
    private final ArrayDeque<Runnable> pacedCompletions = new ArrayDeque<>();
    private final Map<UUID, Optional<CampusTemplateMetadata>> campusMetadata = new HashMap<>();
    private final StampedCache<TemplateSnapshot> templateSnapshots = new StampedCache<>(
            WorldModule::loadTemplateSnapshot, CampusTemplateMetadata.FILE_NAME, BuildingCatalog.fileName,
            CampusAreaCatalog.FILE_NAME, PEOPLE_READY_MARKER, "region", "poi", "dimensions");
    private final StampedCache<List<BuildingCatalog.Building>> campusBuildingLists = new StampedCache<>(
            WorldModule::loadCampusBuildings, BuildingCatalog.fileName, CampusTemplateMetadata.FILE_NAME);
    private boolean pacedDrainScheduled;
    private boolean shuttingDown;
    private World authenticationWorld;
    private World hubWorld;
    private WorldPlacement hubPlacement = WorldPlacement.NONE;
    private Location authenticationSpawn;
    private Location hubSpawn;
    private World journeyWorld;
    private World placeWorld;
    private Entry sharedCampusEntry;
    private World survivalWorld;
    private World survivalNetherWorld;
    private World survivalEndWorld;
    private StructureNbtLoader.Metadata peopleStructureMetadata;
    private boolean peopleStructureMetadataResolved;
    private boolean peopleTemplatePreparing;
    private boolean peopleTemplateReady;
    private long peopleTemplateBuildStartedAtMillis;

    public WorldModule(JavaPlugin plugin) {
        this(plugin, new WorldIo("hill175-world-io"), MainThread.paper(plugin));
    }

    WorldModule(JavaPlugin plugin, WorldIo io, MainThread mainThread) {
        this.plugin = plugin;
        this.io = io;
        this.mainThread = mainThread;
        this.survivalSeed = loadOrCreateSurvivalSeed();
    }

    /**
     * Stops background world-folder work. Queued template copies are abandoned (no world is created
     * afterwards), deletions already queued get a short window to finish. Safe to call repeatedly.
     */
    public void shutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;
        peopleCreations.values().forEach(creation -> creation.cancelled = true);
        pacedCompletions.clear();
        io.shutdown(WORLD_IO_SHUTDOWN_WAIT_MILLIS, plugin.getLogger());
    }

    public void initialize() {
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onPluginDisable(PluginDisableEvent event) {
                if (event.getPlugin() == plugin) {
                    shutdown();
                }
            }
        }, plugin);
        removeLeftoverPeopleCopies();
        String authenticationName = plugin.getConfig().getString("worlds.authentication", "hill_auth");
        WorldPlacement authenticationPlacement = installSuppliedWorld(
                authenticationName, "worlds.authentication-template-folder", "world-templates/hill_auth");
        authenticationWorld = loadImportedWorld(authenticationName);
        journeyWorld = loadVoidWorld(plugin.getConfig().getString("worlds.journey", "hill_journey"));
        placeWorld = loadVoidWorld(plugin.getConfig().getString("worlds.place", "hill_place"));
        String survivalName = plugin.getConfig().getString("worlds.survival", "world");
        survivalWorld = loadSurvivalWorld(survivalName, World.Environment.NORMAL);
        survivalNetherWorld = loadSurvivalWorld(
                plugin.getConfig().getString("worlds.survival-nether", survivalName + "_nether"),
                World.Environment.NETHER
        );
        survivalEndWorld = loadSurvivalWorld(
                plugin.getConfig().getString("worlds.survival-end", survivalName + "_the_end"),
                World.Environment.THE_END
        );

        String hubName = plugin.getConfig().getString("worlds.hub", "hill_hub");
        hubPlacement = installSuppliedWorld(hubName, "worlds.hub-template-folder", "world-templates/hill_hub");
        hubWorld = loadImportedWorld(hubName);
        if (hubWorld == null) {
            throw new IllegalStateException("Could not load hub world " + hubName);
        }

        configureWorld(authenticationWorld);
        configureWorld(hubWorld);
        configureWorld(journeyWorld);
        configureWorld(placeWorld);
        configureSurvivalWorld(survivalWorld);
        configureSurvivalWorld(survivalNetherWorld);
        configureSurvivalWorld(survivalEndWorld);
        if (isNearlyEmpty(authenticationWorld)) {
            buildAuthenticationLobby();
        }
        if (isNearlyEmpty(hubWorld)) {
            buildFallbackHub();
        }
        authenticationSpawn = arrivalPoint(authenticationWorld, authenticationPlacement, "worlds.authentication-spawn");
        hubSpawn = arrivalPoint(hubWorld, hubPlacement, "worlds.hub-spawn");
        resolvePeopleStructureMetadata();
        beginPeopleTemplatePreparation();
        if (plugin.getConfig().getBoolean("shared-campus.enabled", false)) {
            World campus = loadSharedCampus();
            sharedCampusEntry = new Entry(UUID.nameUUIDFromBytes("hill175:shared-campus".getBytes(StandardCharsets.UTF_8)),
                    Category.PEOPLE, Set.of(), campus.getName(), peopleRegion(campus.getName(), campus), 0);
            sharedCampusEntry.title("Shared Hill Campus");
        }
    }

    /** Environmental bounds only. A shared campus is never stored as a participant submission. */
    public Optional<Entry> sharedCampusEntry() { return Optional.ofNullable(sharedCampusEntry); }

    public boolean isSharedCampus(Entry entry) { return entry != null && entry == sharedCampusEntry; }

    public boolean isSharedCampus(World world) {
        return sharedCampusEntry != null && world != null && sharedCampusEntry.worldName().equals(world.getName());
    }

    /** Existing student work is independent of later template or structure changes. */
    World loadSharedCampus() {
        String name = "hill_campus";
        World world = Bukkit.getWorld(name);
        if (world == null) {
            Path original = new File(Bukkit.getWorldContainer(), name).toPath();
            Path migrated = migratedWorldFolder(name).toPath();
            Path saved = Files.isDirectory(migrated) ? migrated : original;
            if (!Files.exists(saved)) return createPeopleWorldBlocking(name);
            if (CampusTemplateMetadata.read(saved).isEmpty()) {
                throw new IllegalStateException("The saved shared campus metadata is missing. Existing student work was preserved at " + saved);
            }
            world = peopleWorldCreator(name, saved).createWorld();
            if (world == null) throw new IllegalStateException("Could not open the saved shared campus.");
        }
        configureWorld(world);
        applyPeopleWorldSettings(world);
        markPeopleWorldReady(world, null);
        return world;
    }

    public boolean isPeopleWorldReady(String worldName) {
        return readyPeopleWorlds.contains(worldName);
    }

    /** True while a People world is being copied or opened in the background. */
    public boolean isPeopleWorldProvisioning(String worldName) {
        return peopleCreations.containsKey(worldName);
    }

    public void whenPeopleWorldReady(String worldName, Runnable callback) {
        whenPeopleWorldReady(worldName, callback, null);
    }

    /**
     * Runs the callback when the world is ready, or the failure handler if its creation fails
     * (the copy could not be made, or the world was removed first). Both run on the server thread.
     */
    public void whenPeopleWorldReady(String worldName, Runnable callback, Consumer<RuntimeException> failure) {
        if (isPeopleWorldReady(worldName)) {
            callback.run();
            return;
        }
        waitingPeopleWorldCallbacks.computeIfAbsent(worldName, ignored -> new ArrayList<>()).add(callback);
        if (failure != null) {
            waitingPeopleWorldFailures.computeIfAbsent(worldName, ignored -> new ArrayList<>()).add(failure);
        }
    }

    public Location authenticationSpawn() {
        return authenticationSpawn.clone();
    }

    public Location hubSpawn() {
        return hubSpawn.clone();
    }

    public World hubWorld() {
        return hubWorld;
    }

    public World survivalWorld() {
        return survivalWorld;
    }

    public World survivalNetherWorld() {
        return survivalNetherWorld;
    }

    public World survivalEndWorld() {
        return survivalEndWorld;
    }

    public boolean isSurvivalWorld(World world) {
        return sameWorld(world, survivalWorld)
                || sameWorld(world, survivalNetherWorld)
                || sameWorld(world, survivalEndWorld);
    }

    public boolean isSurvivalWorld(Location location) {
        return location != null && isSurvivalWorld(location.getWorld());
    }

    public Location survivalSpawn() {
        Location configuredOverride = configuredSpawn(survivalWorld, "worlds.survival-spawn");
        if (configuredOverride != null) {
            return configuredOverride;
        }
        Location spawn = survivalWorld.getSpawnLocation().clone().add(0.5, 0.1, 0.5);
        return new Location(survivalWorld, spawn.getX(), spawn.getY(), spawn.getZ(), 0.0f, 0.0f);
    }

    public List<Location> hubGuideRow(int count) {
        Location center = suppliedNpcLocation("row");
        if (center == null) center = suppliedNpcLocation("minigames");
        if (center == null) center = suppliedNpcLocation("journey");
        if (center == null) {
            center = hubSpawn();
            center.setPitch(0);
            center.add(center.getDirection().multiply(4));
            center.setYaw(Location.normalizeYaw(center.getYaw() + 180));
        }
        double facing = Math.toRadians(90 * Math.round(center.getYaw() / 90f));
        long acrossX = Math.round(Math.cos(facing));
        long acrossZ = Math.round(Math.sin(facing));
        List<Location> row = new ArrayList<>(count);
        for (int slot = 0; slot < count; slot++) {
            int offset = 2 * slot - (count - 1);
            row.add(center.clone().add(offset * acrossX, 0, offset * acrossZ));
        }
        return row;
    }

    public void loadPreviousHubGuideChunks() {
        for (String name : List.of("journey", "place", "people", "minigames")) {
            Location previous = suppliedNpcLocation(name);
            if (previous != null) previous.getChunk().load();
        }
    }

    public Allocation allocate(Category category, int allocationIndex, UUID entryId) {
        return allocate(category, allocationIndex, entryId, null);
    }

    public Allocation allocate(Category category, int allocationIndex, UUID entryId, String buildingId) {
        return switch (category) {
            case JOURNEY -> allocatePlot(journeyWorld, category, allocationIndex, 96);
            case PLACE -> allocateBuilding(entryId, buildingId);
            case PEOPLE -> allocatePeople(entryId);
        };
    }

    public List<BuildingCatalog.Building> buildings() {
        return buildingCatalog().buildings();
    }

    public Optional<Location> campusDestination(Entry entry, int x, int z) {
        return campusDestination(entry, x, z, null);
    }

    public Optional<Location> campusDestination(Entry entry, int x, int z, Integer preferredY) {
        if (!isCampusDestinationColumn(entry, x, z)) return Optional.empty();
        ensureEntryWorld(entry);
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) return Optional.empty();
        return campusDestination(entry, world, x, z, preferredY, ChunkAccess.UNGUARDED);
    }

    /**
     * Like {@link #campusDestination(Entry, int, int, Integer)} but loads the chunks it reads
     * asynchronously first. The future completes on the server thread.
     */
    public CompletableFuture<Optional<Location>> campusDestinationAsync(Entry entry, int x, int z, Integer preferredY) {
        if (!isCampusDestinationColumn(entry, x, z)) return CompletableFuture.completedFuture(Optional.empty());
        try {
            ensureEntryWorld(entry);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) return CompletableFuture.completedFuture(Optional.empty());
        return AsyncChunks.whenLoaded(plugin, mainThread, world,
                access -> campusDestination(entry, world, x, z, preferredY, access));
    }

    private static boolean isCampusDestinationColumn(Entry entry, int x, int z) {
        if (entry.category() != Category.PEOPLE && !isPrivatePlace(entry)) return false;
        BuildRegion region = entry.region();
        return x >= region.minX() && x <= region.maxX() && z >= region.minZ() && z <= region.maxZ();
    }

    private Optional<Location> campusDestination(Entry entry, World world, int x, int z, Integer preferredY,
                                                 ChunkAccess access) {
        BuildRegion region = entry.region();
        int y;
        if (preferredY == null) {
            access.require(world, x, z);
            y = world.getHighestBlockYAt(x, z) + 1;
        } else {
            y = preferredY;
        }
        y = Math.clamp(y, region.minY() + 1, region.maxY() - 1);
        return safeStandingLocation(world, region, new Location(world, x + 0.5, y, z + 0.5), access);
    }

    public Optional<BuildingCatalog.Building> building(String id) {
        if (id != null && id.startsWith("area-")) return area(id).map(CampusAreaCatalog.Area::envelope);
        return buildingCatalog().find(id);
    }

    public List<CampusAreaCatalog.Area> areas() {
        TemplateSnapshot snapshot = templateSnapshot();
        snapshot.catalog().get();
        return snapshot.areas().get().areas();
    }

    public Optional<CampusAreaCatalog.Area> area(String id) {
        return areas().stream().filter(area -> area.id().equals(id)).findFirst();
    }

    private BuildingCatalog buildingCatalog() {
        return templateSnapshot().catalog().get();
    }

    public BuildRegion campusSelectionRegion() {
        TemplateSnapshot snapshot = templateSnapshot();
        snapshot.catalog().get();
        return snapshot.metadata().get()
                .map(metadata -> metadata.region("hill_campus_selection", -64, 320))
                .orElseThrow(() -> new IllegalStateException("The installed campus needs measured bounds for its building map."));
    }

    /**
     * The validated template with its parsed catalogs. Validation and parsing happen when the
     * template files change (checked at most every few seconds), never on every menu or teleport.
     */
    private TemplateSnapshot templateSnapshot() {
        File template = resolveTemplateFolder();
        if (template == null) return TemplateSnapshot.UNAVAILABLE;
        return templateSnapshots.get(template.toPath());
    }

    /** Forgets cached template data after the template folder is replaced or rebuilt. */
    private void invalidateTemplateCaches() {
        templateSnapshots.invalidateAll();
        campusBuildingLists.invalidateAll();
    }

    private static TemplateSnapshot loadTemplateSnapshot(Path folder) {
        if (!isGeneratedAnvilTemplateReady(folder)) return TemplateSnapshot.UNAVAILABLE;
        return new TemplateSnapshot(true,
                Outcome.of(() -> BuildingCatalog.read(folder)),
                Outcome.of(() -> CampusAreaCatalog.read(folder)),
                Outcome.of(() -> CampusTemplateMetadata.read(folder)));
    }

    /** A value computed once, or the failure to report each time it is needed. */
    private record Outcome<T>(T value, RuntimeException failure) {
        static <T> Outcome<T> of(java.util.function.Supplier<T> compute) {
            try {
                return new Outcome<>(compute.get(), null);
            } catch (RuntimeException exception) {
                return new Outcome<>(null, exception);
            }
        }

        static <T> Outcome<T> failed(String message) {
            return new Outcome<>(null, new IllegalStateException(message));
        }

        T get() {
            if (failure != null) throw new IllegalStateException(failure.getMessage(), failure);
            return value;
        }
    }

    private record TemplateSnapshot(boolean ready, Outcome<BuildingCatalog> catalog, Outcome<CampusAreaCatalog> areas,
                                    Outcome<Optional<CampusTemplateMetadata>> metadata) {
        private static final String UNAVAILABLE_MESSAGE =
                "The installed campus template is unavailable; Place selection is paused.";
        static final TemplateSnapshot UNAVAILABLE = new TemplateSnapshot(false,
                Outcome.failed(UNAVAILABLE_MESSAGE), Outcome.failed(UNAVAILABLE_MESSAGE),
                Outcome.failed(UNAVAILABLE_MESSAGE));
    }

    public void ensureEntryWorld(Entry entry) {
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null && entry.category() == Category.PEOPLE && isPeopleWorldProvisioning(entry.worldName())) {
            return; // A background copy is running; callers wait for whenPeopleWorldReady.
        }
        if (world == null && entry.category() == Category.PEOPLE) {
            if (entry.selectedBuildingId().equals("personal-campus")) {
                Path original = new File(Bukkit.getWorldContainer(), entry.worldName()).toPath();
                Path migrated = migratedWorldFolder(entry.worldName()).toPath();
                Path saved = Files.isDirectory(migrated) ? migrated : original;
                if (!Files.isDirectory(saved.resolve("region")) || CampusTemplateMetadata.read(saved).isEmpty()) {
                    throw new IllegalStateException("Your saved campus is unavailable. Staff must recover it; no replacement was created.");
                }
                world = peopleWorldCreator(entry.worldName(), saved).createWorld();
                if (world == null) throw new IllegalStateException("Your saved campus could not be opened.");
                readyPeopleWorlds.add(entry.worldName());
            } else {
                beginPeopleWorld(entry.worldName(), false, 0);
                world = Bukkit.getWorld(entry.worldName());
            }
        }
        if (world == null && isPrivatePlace(entry)) {
            world = loadBuildingWorld(entry.worldName(), entry.region(), false);
        }
        if (world == null && entry.category() != Category.PEOPLE) {
            throw new IllegalStateException("Plot world is unavailable: " + entry.worldName());
        }
        if (world != null) {
            configureWorld(world);
            if (entry.category() == Category.PEOPLE) {
                applyPeopleWorldSettings(world);
            }
            if (isPrivatePlace(entry)) {
                applyBuildingWorldSettings(world, entry.region());
            }
        }
    }

    /** Updates older People entries to the current structure/world-height build bounds. */
    public boolean synchronizePeopleRegion(Entry entry) {
        if (entry.category() != Category.PEOPLE || entry.selectedBuildingId().equals("personal-campus")) {
            return false;
        }
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return false;
        }
        BuildRegion expected = peopleRegion(entry.worldName(), world);
        if (expected.equals(entry.region())) {
            return false;
        }
        entry.region(expected);
        return true;
    }

    public Location entrySpawn(Entry entry) {
        ensureEntryWorld(entry);
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return hubSpawn();
        }
        return entrySpawn(entry, world, ChunkAccess.UNGUARDED);
    }

    private Location entrySpawn(Entry entry, World world, ChunkAccess access) {
        if (isPrivatePlace(entry)) {
            Location preferred = placeArrival(entry, world, access);
            return safeBuildingStandingLocation(world, entry.region(), preferred, access).orElse(preferred);
        }
        if (entry.category() == Category.PEOPLE) {
            return world.getSpawnLocation().clone().add(0.5, 0.1, 0.5);
        }
        int y = entry.category() == Category.PLACE ? BUILD_BASE_Y + 2 : BUILD_BASE_Y + 3;
        return new Location(world, entry.region().centerX() + 0.5, y, entry.region().centerZ() + 0.5, 0.0f, 0.0f);
    }

    /**
     * Resolves a safe, two-block-tall standing position near the normal entry spawn. The search is
     * intentionally constrained to the entry region so a safety fallback can never grant access to
     * a neighboring plot.
     */
    public Optional<Location> safeEntrySpawn(Entry entry) {
        ensureEntryWorld(entry);
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return Optional.empty();
        }
        return safeEntrySpawn(entry, world, ChunkAccess.UNGUARDED);
    }

    private Optional<Location> safeEntrySpawn(Entry entry, World world, ChunkAccess access) {
        Location preferred = entrySpawn(entry, world, access);
        if (preferred.getWorld() == null || !entry.worldName().equals(preferred.getWorld().getName())) {
            return Optional.empty();
        }
        return isPrivatePlace(entry) ? safeBuildingStandingLocation(world, entry.region(), preferred, access)
                : safeStandingLocation(world, entry.region(), preferred, access);
    }

    /** Where a player lands in an entry: a saved position that is still safe, else the safe spawn. */
    public record EntryArrival(Optional<Location> destination, boolean resumed) {
    }

    /**
     * Resolves the arrival point for an entry, loading the chunks it needs asynchronously instead
     * of on the server thread. {@code savedReturn} (may be null) is preferred when it is still safe.
     * The future completes on the server thread.
     */
    public CompletableFuture<EntryArrival> entryArrivalAsync(Entry entry, Location savedReturn) {
        try {
            ensureEntryWorld(entry);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return CompletableFuture.completedFuture(new EntryArrival(Optional.empty(), false));
        }
        return AsyncChunks.whenLoaded(plugin, mainThread, world, access -> {
            if (savedReturn != null) {
                Location saved = savedReturn.clone();
                saved.setWorld(world);
                if (isSafeCampusReturn(entry, saved, access)) return new EntryArrival(Optional.of(saved), true);
            }
            return new EntryArrival(safeEntrySpawn(entry, world, access), false);
        });
    }

    public boolean isSafeCampusReturn(Entry entry, Location location) {
        return isSafeCampusReturn(entry, location, ChunkAccess.UNGUARDED);
    }

    private boolean isSafeCampusReturn(Entry entry, Location location, ChunkAccess access) {
        return location.getWorld() != null && entry.region().contains(location) && hasSafeBodySpace(location, access);
    }

    public boolean hasSafeBodySpace(Location location) {
        return hasSafeBodySpace(location, ChunkAccess.UNGUARDED);
    }

    private boolean hasSafeBodySpace(Location location, ChunkAccess access) {
        World world = location.getWorld();
        if (world == null || !world.getWorldBorder().isInside(location)
                || location.getY() < world.getMinHeight() || location.getY() + 1.8 > world.getMaxHeight()) return false;
        var body = new BoundingBox(location.getX() - 0.3, location.getY(), location.getZ() - 0.3,
                location.getX() + 0.3, location.getY() + 1.8, location.getZ() + 0.3);
        var blockBounds = new BoundingBox(0, 0, 0, 1, 1, 1);
        for (int x = (int) Math.floor(body.getMinX()); x <= Math.floor(body.getMaxX()); x++) {
            for (int y = Math.max(world.getMinHeight(), location.getBlockY() - 1);
                 y < world.getMaxHeight() && y <= Math.floor(body.getMaxY()); y++) {
                for (int z = (int) Math.floor(body.getMinZ()); z <= Math.floor(body.getMaxZ()); z++) {
                    access.require(world, x, z);
                    Block block = world.getBlockAt(x, y, z);
                    BoundingBox localBody = body.clone().shift(-x, -y, -z);
                    if (block.getCollisionShape().overlaps(localBody)
                            || (block.isLiquid() || isUnsafeBodyMaterial(block.getType())) && blockBounds.overlaps(localBody)) return false;
                }
            }
        }
        return true;
    }

    private Optional<Location> safeBuildingStandingLocation(World world, BuildRegion region, Location preferred) {
        return safeBuildingStandingLocation(world, region, preferred, ChunkAccess.UNGUARDED);
    }

    private Optional<Location> safeBuildingStandingLocation(World world, BuildRegion region, Location preferred,
                                                            ChunkAccess access) {
        int x = Math.clamp(preferred.getBlockX(), region.minX(), region.maxX());
        int y = Math.clamp(preferred.getBlockY(), region.minY() + 1, region.maxY() - 1);
        int z = Math.clamp(preferred.getBlockZ(), region.minZ(), region.maxZ());
        BuildRegion nearby = new BuildRegion(region.worldName(),
                Math.max(region.minX(), x - 16), Math.max(region.minY(), y - 16), Math.max(region.minZ(), z - 16),
                Math.min(region.maxX(), x + 16), Math.min(region.maxY(), y + 16), Math.min(region.maxZ(), z + 16));
        return safeStandingLocation(world, nearby, preferred, access);
    }

    private Optional<Location> safeStandingLocation(World world, BuildRegion region, Location preferred,
                                                    ChunkAccess access) {
        return SafeSpawnFinder.find(
                region,
                preferred.getBlockX(),
                preferred.getBlockY(),
                preferred.getBlockZ(),
                new SafeSpawnFinder.CellSafety() {
                    @Override
                    public boolean canOccupy(int x, int y, int z) {
                        access.require(world, x, z);
                        Block block = world.getBlockAt(x, y, z);
                        Material material = block.getType();
                        return block.isPassable() && !block.isLiquid() && !isUnsafeBodyMaterial(material);
                    }

                    @Override
                    public boolean canStandOn(int x, int y, int z) {
                        access.require(world, x, z);
                        Block block = world.getBlockAt(x, y, z);
                        Material material = block.getType();
                        return material.isSolid() && !block.isPassable() && !isUnsafeFloorMaterial(material);
                    }
                }
        ).map(spawn -> new Location(
                world,
                spawn.x() + 0.5,
                spawn.y() + 0.05,
                spawn.z() + 0.5,
                preferred.getYaw(),
                preferred.getPitch()
        ));
    }

    private Location placeArrival(Entry entry, World world, ChunkAccess access) {
        if (entry.selectedBuildingId().startsWith("area-")) {
            BuildRegion part = entry.editableRegions().getFirst();
            return surfaceLocation(world, part.centerX(), part.centerZ(), access);
        }
        return campusBuildings(world).stream()
                .filter(building -> building.id().equals(entry.selectedBuildingId()))
                .findFirst()
                .map(building -> buildingApproach(world, building, entry.region(), access))
                .orElseGet(() -> surfaceLocation(world, entry.region().centerX(), entry.region().centerZ(), access));
    }

    private Location buildingApproach(World world, BuildingCatalog.Building building, BuildRegion bounds,
                                      ChunkAccess access) {
        int x = Math.clamp(building.centerX(), bounds.minX(), bounds.maxX());
        int z = Math.clamp(building.maxZ() + 3, bounds.minZ(), bounds.maxZ());
        Location location = surfaceLocation(world, x, z, access);
        double deltaX = building.centerX() + 0.5 - location.getX();
        double deltaZ = building.centerZ() + 0.5 - location.getZ();
        location.setYaw((float) Math.toDegrees(Math.atan2(-deltaX, deltaZ)));
        return location;
    }

    private Location surfaceLocation(World world, int x, int z, ChunkAccess access) {
        access.require(world, x, z);
        int y = Math.clamp(world.getHighestBlockYAt(x, z) + 1, world.getMinHeight() + 1, world.getMaxHeight() - 2);
        return new Location(world, x + 0.5, y + 0.05, z + 0.5, 0.0f, 0.0f);
    }

    /** A safe campus-map destination, restricted to the terrain available to this entry. */
    public Optional<Location> buildingDestination(Entry entry, String buildingId) {
        if (entry == null || buildingId == null || buildingId.isBlank()) {
            return Optional.empty();
        }
        ensureEntryWorld(entry);
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return Optional.empty();
        }
        return buildingDestination(entry, world, buildingId, ChunkAccess.UNGUARDED);
    }

    /**
     * Like {@link #buildingDestination(Entry, String)} but loads the chunks it reads asynchronously
     * first. The future completes on the server thread.
     */
    public CompletableFuture<Optional<Location>> buildingDestinationAsync(Entry entry, String buildingId) {
        if (entry == null || buildingId == null || buildingId.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        try {
            ensureEntryWorld(entry);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return AsyncChunks.whenLoaded(plugin, mainThread, world,
                access -> buildingDestination(entry, world, buildingId, access));
    }

    private Optional<Location> buildingDestination(Entry entry, World world, String buildingId, ChunkAccess access) {
        BuildRegion bounds = cameraRegion(entry);
        return campusBuildings(world).stream()
                .filter(building -> building.id().equals(buildingId))
                .filter(building -> bounds.contains(building.centerX(), bounds.minY(), building.centerZ()))
                .findFirst()
                .flatMap(building -> safeBuildingStandingLocation(world, bounds,
                        buildingApproach(world, building, bounds, access), access));
    }

    /** Viewing space is deliberately separate from the region that grants block editing. */
    public BuildRegion cameraRegion(Entry entry) {
        World world = Bukkit.getWorld(entry.worldName());
        int minHeight = world == null ? -64 : world.getMinHeight();
        int maxHeight = world == null ? 320 : world.getMaxHeight();
        if (isPrivatePlace(entry)) {
            Optional<CampusTemplateMetadata> campus = world == null
                    ? CampusTemplateMetadata.read(locateWorldFolder(entry.worldName(), null)) : campusMetadata(world);
            return campus.map(metadata -> buildingCameraRegion(entry.region(), minHeight, maxHeight, metadata))
                    .orElse(entry.region());
        }
        int margin = entry.category() == Category.PEOPLE ? 0 : 24;
        return expandedCameraRegion(entry.region(), margin, minHeight, maxHeight, null);
    }

    static BuildRegion expandedCameraRegion(BuildRegion region, int margin, int minHeight, int maxHeight,
                                             BuildRegion campus) {
        int minX = region.minX() - margin;
        int maxX = region.maxX() + margin;
        int minZ = region.minZ() - margin;
        int maxZ = region.maxZ() + margin;
        if (campus != null) {
            minX = Math.max(minX, campus.minX());
            maxX = Math.min(maxX, campus.maxX());
            minZ = Math.max(minZ, campus.minZ());
            maxZ = Math.min(maxZ, campus.maxZ());
        }
        return new BuildRegion(region.worldName(), minX, minHeight, minZ, maxX, maxHeight - 1, maxZ);
    }

    private static BuildRegion buildingCameraRegion(BuildRegion region, int minHeight, int maxHeight,
                                                     CampusTemplateMetadata campus) {
        return expandedCameraRegion(region, 96, minHeight, maxHeight,
                campus.region(region.worldName(), minHeight, maxHeight));
    }

    private BuildRegion templateCameraRegion(BuildRegion region) {
        CampusTemplateMetadata campus = templateSnapshot().metadata().get()
                .orElseThrow(() -> new IllegalStateException("The installed campus needs measured bounds for Place entries."));
        return buildingCameraRegion(region, -64, 320, campus);
    }

    /**
     * Resolves the safe feet position that reproduces a saved eye-level camera pose without
     * teleporting the player's body into a block, dangerous fluid, another world, or outside the
     * entry/world border.
     */
    public Optional<Location> safeCameraTeleport(Entry entry, CameraPose pose, double eyeHeight) {
        if (entry == null || pose == null) {
            return Optional.empty();
        }
        World world = Bukkit.getWorld(pose.worldName());
        if (world == null || !entry.worldName().equals(pose.worldName())) {
            return Optional.empty();
        }
        return CameraPoseResolver.resolve(
                cameraRegion(entry),
                pose,
                eyeHeight,
                (x, y, z) -> world.getWorldBorder().isInside(new Location(world, x, y, z)),
                (x, y, z) -> {
                    Block block = world.getBlockAt(x, y, z);
                    return block.isPassable() && !block.isLiquid() && !isUnsafeBodyMaterial(block.getType());
                }
        ).map(resolved -> new Location(
                world,
                resolved.x(),
                resolved.feetY(),
                resolved.z(),
                resolved.yaw(),
                resolved.pitch()
        ));
    }

    private static boolean isUnsafeBodyMaterial(Material material) {
        return switch (material) {
            case FIRE, SOUL_FIRE, WATER, LAVA, POWDER_SNOW, SWEET_BERRY_BUSH, WITHER_ROSE, NETHER_PORTAL,
                    END_PORTAL -> true;
            default -> false;
        };
    }

    private static boolean isUnsafeFloorMaterial(Material material) {
        return switch (material) {
            case FIRE, SOUL_FIRE, WATER, LAVA, POWDER_SNOW, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                    SWEET_BERRY_BUSH, WITHER_ROSE, POINTED_DRIPSTONE, NETHER_PORTAL, END_PORTAL -> true;
            default -> false;
        };
    }

    public boolean isResetting(UUID entryId) {
        return resetOperations.containsKey(entryId);
    }

    public void reset(Entry entry, Runnable completion) {
        reset(entry, completion, ignored -> {
        });
    }

    public void reset(Entry entry, Runnable completion, Consumer<RuntimeException> failure) {
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> reset(entry, completion, failure));
            return;
        }

        ResetOperation existing = resetOperations.get(entry.id());
        if (existing != null) {
            existing.callbacks.add(new ResetCallback(completion, failure));
            return;
        }

        ResetOperation operation = new ResetOperation(completion, failure);
        resetOperations.put(entry.id(), operation);
        try {
            if (entry.category() == Category.PEOPLE) {
                resetPeople(entry);
                return;
            }
            if (isPrivatePlace(entry)) {
                resetBuilding(entry);
                return;
            }
            ensureEntryWorld(entry);
            World world = Bukkit.getWorld(entry.worldName());
            if (world == null) {
                throw new IllegalStateException("Entry world is unavailable: " + entry.worldName());
            }
            new RegionClearTask(
                    entry.id(),
                    world,
                    entry.category(),
                    entry.region()
            ).runTaskTimer(plugin, 1L, 1L);
        } catch (RuntimeException exception) {
            failReset(entry.id(), exception);
        }
    }

    /**
     * Unloads a private world on the server thread and deletes its folder on the world IO thread.
     * Returns false when this is not a private world or it could not be unloaded; true once the
     * deletion is queued (a failure to remove the files is logged and leaves them for staff).
     */
    public boolean deletePrivateWorld(Entry entry) {
        return deletePrivateWorld(entry, null);
    }

    /** As {@link #deletePrivateWorld(Entry)}; {@code deleted} learns later whether the folder was removed. */
    public boolean deletePrivateWorld(Entry entry, Consumer<Boolean> deleted) {
        if (!((entry.category() == Category.PEOPLE && entry.worldName().startsWith("hill_people_"))
                || isPrivatePlace(entry))) {
            return false;
        }
        String worldName = entry.worldName();
        readyPeopleWorlds.remove(worldName);
        waitingPeopleWorldCallbacks.remove(worldName);
        waitingPeopleWorldFailures.remove(worldName);
        cancelPeopleCreation(worldName);
        World world = Bukkit.getWorld(worldName);
        Path worldPath = locateWorldFolder(worldName, world);
        if (world != null) {
            for (org.bukkit.entity.Player player : world.getPlayers()) {
                player.teleport(hubSpawn());
            }
            if (!unloadPeopleWorld(world)) {
                plugin.getLogger().severe("Could not unload private world " + worldName);
                return false;
            }
        }
        deleteFolderAsync(worldPath, deleted);
        return true;
    }

    private boolean unloadPeopleWorld(World world) {
        if (!Bukkit.unloadWorld(world, false)) {
            return false;
        }
        campusMetadata.remove(world.getUID());
        campusBuildingLists.invalidate(world.getWorldFolder().toPath());
        return true;
    }

    private World loadImportedWorld(String worldName) {
        World loaded = Bukkit.getWorld(worldName);
        if (loaded != null) {
            return loaded;
        }

        File legacyImport = new File(Bukkit.getWorldContainer(), worldName);
        File migratedWorld = migratedWorldFolder(worldName);
        if (migratedWorld.isDirectory()) {
            deleteMigratedHubImport(legacyImport.toPath(), worldName);
            return WorldCreator.name(worldName).createWorld();
        }
        if (!legacyImport.isDirectory()) {
            return loadVoidWorld(worldName);
        }

        World imported = WorldCreator.name(worldName).createWorld();
        if (imported != null) {
            deleteMigratedHubImport(legacyImport.toPath(), worldName);
        }
        return imported;
    }

    private Allocation allocatePlot(World world, Category category, int allocationIndex, int spacing) {
        int column = allocationIndex % PLOTS_PER_ROW;
        int row = allocationIndex / PLOTS_PER_ROW;
        int minX = column * spacing;
        int minZ = row * spacing;
        BuildRegion region = new BuildRegion(
                world.getName(),
                minX,
                BUILD_BASE_Y,
                minZ,
                minX + category.width() - 1,
                BUILD_BASE_Y + category.height() - 1,
                minZ + category.depth() - 1
        );
        preparePlot(world, category, region);
        return new Allocation(world.getName(), region, allocationIndex);
    }

    public static boolean isPrivatePlace(Entry entry) {
        return entry != null && entry.category() == Category.PLACE
                && entry.worldName().matches("hill_place_[a-f0-9]{12}");
    }

    private Allocation allocateBuilding(UUID entryId, String buildingId) {
        BuildingCatalog.Building selected = building(buildingId).orElseThrow(() ->
                new IllegalStateException("Choose a campus area or building from the Place menu before creating an entry."));
        String worldName = "hill_place_" + entryId.toString().replace("-", "").substring(0, 12);
        Optional<CampusAreaCatalog.Area> area = buildingId.startsWith("area-") ? area(buildingId) : Optional.empty();
        BuildRegion region = selected.region(worldName, -64, 320, area.isPresent() ? 0 : 16);
        Path destination = migratedWorldFolder(worldName).toPath();
        if (Files.exists(destination) || Files.exists(new File(Bukkit.getWorldContainer(), worldName).toPath())
                || Bukkit.getWorld(worldName) != null) {
            throw new IllegalStateException("A saved world already uses this entry identifier; it was preserved.");
        }
        try {
            BuildingTemplate.copy(resolveTemplateFolder().toPath(), destination, templateCameraRegion(region));
            World world = loadBuildingWorld(worldName, region, true);
            return new Allocation(world.getName(), region, 0, area.map(value -> value.regions(worldName)).orElse(List.of(region)));
        } catch (IOException exception) {
            deleteDirectorySafely(destination);
            throw new IllegalStateException("Could not copy the selected Hill building; no entry was created.", exception);
        } catch (RuntimeException exception) {
            World loaded = Bukkit.getWorld(worldName);
            if (loaded == null || unloadPeopleWorld(loaded)) {
                deleteDirectorySafely(destination);
            }
            throw exception;
        }
    }

    private World loadBuildingWorld(String worldName, BuildRegion region, boolean isNew) {
        Path folder = locateWorldFolder(worldName, null);
        if (!Files.isDirectory(folder)) {
            throw new IllegalStateException("Your saved Place world is unavailable: " + worldName
                    + ". Ask an operator to restore it or explicitly reset the entry.");
        }
        if (!isNew) {
            extendBuildingTerrain(folder, region);
        }
        World world = WorldCreator.name(worldName)
                .generator(voidGenerator)
                .generateStructures(false)
                .forcedSpawnPosition(Position.block(region.minX() + 2, BUILD_BASE_Y + 2, region.maxZ() - 2), 0, 0)
                .createWorld();
        if (world == null) {
            throw new IllegalStateException("Could not open your selected Hill building: " + worldName);
        }
        configureWorld(world);
        applyBuildingWorldSettings(world, region);
        if (isNew) {
            int x = region.minX() + 2;
            int z = region.maxZ() - 2;
            int y = Math.min(world.getMaxHeight() - 2, world.getHighestBlockYAt(x, z) + 1);
            world.setSpawnLocation(x, y, z);
        }
        return world;
    }

    private void applyBuildingWorldSettings(World world, BuildRegion region) {
        BuildRegion viewing = campusMetadata(world)
                .map(campus -> buildingCameraRegion(region, world.getMinHeight(), world.getMaxHeight(), campus))
                .orElse(region);
        world.getWorldBorder().setCenter((viewing.minX() + viewing.maxX() + 1) / 2.0,
                (viewing.minZ() + viewing.maxZ() + 1) / 2.0);
        world.getWorldBorder().setSize(Math.max(viewing.maxX() - viewing.minX(), viewing.maxZ() - viewing.minZ()) + 3.0);
    }

    private void extendBuildingTerrain(Path folder, BuildRegion region) {
        File source = resolveTemplateFolder();
        if (source == null) {
            return;
        }
        try {
            Optional<CampusTemplateMetadata> campus = CampusTemplateMetadata.read(folder);
            if (campus.isPresent()) {
                BuildRegion viewing = buildingCameraRegion(region, -64, 320, campus.get());
                BuildingTemplate.copyMissingTerrain(source.toPath(), folder, viewing);
            }
        } catch (IOException | IllegalStateException exception) {
            plugin.getLogger().log(Level.WARNING,
                    "Could not extend exterior viewing terrain for " + region.worldName() + "; saved blocks were preserved.", exception);
        }
    }

    private void resetBuilding(Entry entry) {
        // Reset the saved boundary. Catalog updates must not grant a larger area.
        BuildRegion region = entry.region();
        Path current = locateWorldFolder(entry.worldName(), Bukkit.getWorld(entry.worldName()));
        Path staged = current.resolveSibling(entry.worldName() + "_reset_" + UUID.randomUUID().toString().substring(0, 8));
        try {
            BuildingTemplate.copy(resolveTemplateFolder().toPath(), staged, templateCameraRegion(region));
            replaceBuildingWorld(entry, current, staged, region);
            completeReset(entry.id());
        } catch (IOException exception) {
            throw new IllegalStateException("Could not reset the selected Hill building; the saved world was retained.", exception);
        } finally {
            deleteDirectorySafely(staged);
        }
    }

    private void replaceBuildingWorld(Entry entry, Path current, Path staged, BuildRegion region) throws IOException {
        World oldWorld = Bukkit.getWorld(entry.worldName());
        if (oldWorld != null) {
            for (org.bukkit.entity.Player player : List.copyOf(oldWorld.getPlayers())) {
                player.teleport(hubSpawn());
            }
            if (!unloadPeopleWorld(oldWorld)) {
                throw new IllegalStateException("Could not unload your Place world; its saved blocks were preserved.");
            }
        }
        Path retained = Bukkit.getWorldContainer().toPath().resolve("replaced-worlds")
                .resolve(entry.worldName() + "-" + REPLACED_WORLD_STAMP.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(retained.getParent());
        if (Files.exists(current)) {
            Files.move(current, retained);
        }
        try {
            Files.move(staged, current);
            loadBuildingWorld(entry.worldName(), region, true);
            entry.region(region);
        } catch (IOException | RuntimeException exception) {
            restoreBuildingWorld(entry, current, retained);
            throw exception;
        }
    }

    private void restoreBuildingWorld(Entry entry, Path current, Path retained) throws IOException {
        World failed = Bukkit.getWorld(entry.worldName());
        if (failed != null && !unloadPeopleWorld(failed)) {
            throw new IllegalStateException("The replacement could not close; the previous Place world is retained at " + retained);
        }
        deleteDirectorySafely(current);
        if (Files.exists(retained)) {
            Files.move(retained, current);
            loadBuildingWorld(entry.worldName(), entry.region(), false);
        }
    }

    private Allocation allocatePeople(UUID entryId) {
        String worldName = "hill_people_" + entryId.toString().replace("-", "").substring(0, 12);
        if (resolvePeopleStructureMetadata() != null && !isPeopleTemplateReady()) {
            beginPeopleTemplatePreparation();
            throw new IllegalStateException("The People template is still preparing. Try again in about a minute.");
        }
        BuildRegion region = expectedPeopleRegion(worldName);
        beginPeopleWorld(worldName, false, 0);
        return new Allocation(worldName, region, 0);
    }

    /** The build region of a People world, known from the template before the world itself exists. */
    private BuildRegion expectedPeopleRegion(String worldName) {
        Optional<CampusTemplateMetadata> campus;
        try {
            campus = templateSnapshot().metadata().get();
        } catch (IllegalStateException unavailable) {
            campus = Optional.empty();
        }
        return peopleRegion(worldName, campus, PEOPLE_WORLD_MIN_HEIGHT, PEOPLE_WORLD_MAX_HEIGHT);
    }

    /** Startup only: opens a People world, copying the template on the calling thread if it must. */
    private World createPeopleWorldBlocking(String worldName) {
        beginPeopleWorld(worldName, true, 0);
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            throw new IllegalStateException("Could not create People world " + worldName);
        }
        return world;
    }

    /**
     * Makes a People world ready without ever copying or deleting folders on the server thread.
     * Worlds that exist on disk open at once; anything needing a template copy or the removal of
     * a stale folder is queued on the world IO thread and finishes on the server thread, firing the
     * whenPeopleWorldReady callbacks (or their failure handlers). Only one job exists per world name.
     */
    private void beginPeopleWorld(String worldName, boolean blocking, int depth) {
        if (shuttingDown) {
            throw new IllegalStateException("The server is shutting down; the campus was not prepared.");
        }
        if (depth > 3) {
            throw new IllegalStateException("The People world " + worldName + " could not be prepared.");
        }
        if (peopleCreations.containsKey(worldName)) {
            return;
        }
        StructureNbtLoader.Metadata metadata = resolvePeopleStructureMetadata();
        World existing = Bukkit.getWorld(worldName);
        if (existing != null) {
            adoptLoadedPeopleWorld(existing, metadata, blocking, depth);
            return;
        }
        readyPeopleWorlds.remove(worldName);
        PeopleCreation creation = planPeopleCreation(worldName, metadata);
        if (!creation.needsIo()) {
            openPeopleWorld(worldName, metadata, blocking, depth);
            return;
        }
        peopleCreations.put(worldName, creation);
        if (blocking) {
            runCreationInline(creation, depth);
            return;
        }
        io.submit(() -> {
            creation.runIo();
            return null;
        }).whenComplete((ignored, failure) -> mainThread.execute(() -> onCreationIoFinished(creation, failure, depth)));
    }

    private void runCreationInline(PeopleCreation creation, int depth) {
        try {
            creation.runIo();
        } catch (IOException | RuntimeException failure) {
            peopleCreations.remove(creation.worldName, creation);
            throw new IllegalStateException("Could not prepare People world " + creation.worldName, failure);
        }
        peopleCreations.remove(creation.worldName, creation);
        beginPeopleWorld(creation.worldName, true, depth + 1);
    }

    private void onCreationIoFinished(PeopleCreation creation, Throwable failure, int depth) {
        if (peopleCreations.get(creation.worldName) != creation || creation.cancelled || shuttingDown) {
            return; // Removed or shut down while queued; the folder cleanup was queued behind this job.
        }
        if (failure != null) {
            peopleCreations.remove(creation.worldName, creation);
            failPeopleWorld(creation.worldName, asRuntimeFailure(creation.worldName, failure));
            return;
        }
        postPaced(() -> resumePeopleCreation(creation, depth));
    }

    /** Opens the world once its folder is in place; one world creation per tick at most. */
    private void resumePeopleCreation(PeopleCreation creation, int depth) {
        if (peopleCreations.get(creation.worldName) != creation || creation.cancelled || shuttingDown) {
            return;
        }
        peopleCreations.remove(creation.worldName, creation);
        try {
            beginPeopleWorld(creation.worldName, false, depth + 1);
        } catch (RuntimeException failure) {
            failPeopleWorld(creation.worldName, failure);
        }
    }

    private static RuntimeException asRuntimeFailure(String worldName, Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        if (cause instanceof TemplateStillPreparing preparing) {
            return preparing;
        }
        return new IllegalStateException("Could not prepare People world " + worldName, cause);
    }

    private void failPeopleWorld(String worldName, RuntimeException failure) {
        readyPeopleWorlds.remove(worldName);
        waitingPeopleWorldCallbacks.remove(worldName);
        List<Consumer<RuntimeException>> handlers = waitingPeopleWorldFailures.remove(worldName);
        plugin.getLogger().log(Level.SEVERE, "People world " + worldName + " could not be prepared", failure);
        if (failure instanceof TemplateStillPreparing) {
            beginPeopleTemplatePreparation();
        }
        if (handlers == null) {
            return;
        }
        for (Consumer<RuntimeException> handler : handlers) {
            try {
                handler.accept(failure);
            } catch (RuntimeException handlerFailure) {
                plugin.getLogger().log(Level.WARNING, "People-world failure callback failed for " + worldName, handlerFailure);
            }
        }
    }

    /** Stops a queued or running creation so its world is never opened; its folder cleanup follows on the IO thread. */
    private void cancelPeopleCreation(String worldName) {
        PeopleCreation creation = peopleCreations.remove(worldName);
        if (creation != null) {
            creation.cancelled = true;
        }
    }

    private void adoptLoadedPeopleWorld(World existing, StructureNbtLoader.Metadata metadata, boolean blocking, int depth) {
        configureWorld(existing);
        applyPeopleWorldSettings(existing);
        if (metadata != null && !hasMatchingPeopleReadyMarker(existing.getWorldFolder().toPath(), metadata)) {
            for (org.bukkit.entity.Player player : existing.getPlayers()) {
                player.teleport(hubSpawn());
            }
            unloadPeopleWorld(existing);
            readyPeopleWorlds.remove(existing.getName());
            beginPeopleWorld(existing.getName(), blocking, depth + 1);
            return;
        }
        markPeopleWorldReady(existing, metadata);
    }

    /** Decides what must happen on disk before the world can open, using cheap checks only. */
    private PeopleCreation planPeopleCreation(String worldName, StructureNbtLoader.Metadata metadata) {
        Path target = new File(Bukkit.getWorldContainer(), worldName).toPath();
        Path migrated = migratedWorldFolder(worldName).toPath();
        List<Path> deletions = new ArrayList<>();
        boolean targetExists = Files.exists(target);
        boolean migratedExists = Files.exists(migrated);
        if (isStalePeopleWorld(target, metadata)) {
            targetExists = false;
            addDeletion(deletions, target);
        }
        if (isStalePeopleWorld(migrated, metadata)) {
            migratedExists = false;
            addDeletion(deletions, migrated);
        }
        File template = resolveTemplateFolder();
        boolean needsCopy = !targetExists && !migratedExists && isConfiguredPeopleTemplateReady(template, metadata);
        Path destination = peopleTemplateCloneDestination(target, migrated);
        Path staging = destination.resolveSibling(worldName + PEOPLE_COPY_SUFFIX);
        return new PeopleCreation(worldName, metadata, deletions, needsCopy ? template.toPath() : null, destination, staging);
    }

    private void addDeletion(List<Path> deletions, Path folder) {
        Path safe = deletableWorldPath(folder);
        if (safe != null) {
            deletions.add(safe);
        }
    }

    private boolean isStalePeopleWorld(Path worldFolder, StructureNbtLoader.Metadata metadata) {
        return metadata != null && Files.isDirectory(worldFolder) && !hasMatchingPeopleReadyMarker(worldFolder, metadata);
    }

    /** Opens a People world whose folder is already in place (copied, saved, or absent for the void fallback). */
    private void openPeopleWorld(String worldName, StructureNbtLoader.Metadata metadata, boolean blocking, int depth) {
        File target = new File(Bukkit.getWorldContainer(), worldName);
        File migrated = migratedWorldFolder(worldName);
        if (migrated.isDirectory()) {
            openSavedPeopleWorld(worldName, migrated, metadata, blocking, depth);
            return;
        }
        File template = resolveTemplateFolder();
        if (!target.exists() && metadata == null && plugin.getConfig().getBoolean("people.require-template", true)) {
            throw new IllegalStateException("The configured People template is unavailable or invalid: "
                    + (template == null ? "<not configured>" : template.getAbsolutePath()));
        }
        boolean hadSavedWorld = target.isDirectory();
        World world;
        if (hadSavedWorld) {
            world = peopleWorldCreator(worldName, target.toPath()).createWorld();
        } else {
            world = peopleWorldCreator(worldName, migrated.toPath())
                    .generator(voidGenerator)
                    .generateStructures(false)
                    .seed(plugin.getConfig().getLong("people.fallback-seed", 175L))
                    .createWorld();
        }
        if (world == null) {
            throw new IllegalStateException("Could not create People world " + worldName);
        }
        configureWorld(world);
        applyPeopleWorldSettings(world);
        if (hadSavedWorld && hasMatchingPeopleReadyMarker(world.getWorldFolder().toPath(), metadata)) {
            markPeopleWorldReady(world, metadata);
            return;
        }
        if (metadata != null) {
            Path created = world.getWorldFolder().toPath();
            unloadPeopleWorld(world);
            deleteFolderAsync(created, null);
            beginPeopleTemplatePreparation();
            throw new IllegalStateException("The People template is still preparing. Try again in about a minute.");
        }
        buildPeopleFallback(world);
        markPeopleWorldReady(world, null);
    }

    private void openSavedPeopleWorld(String worldName, File folder, StructureNbtLoader.Metadata metadata,
                                       boolean blocking, int depth) {
        World world = peopleWorldCreator(worldName, folder.toPath()).createWorld();
        if (world == null) {
            throw new IllegalStateException("Could not load migrated People world " + worldName);
        }
        configureWorld(world);
        applyPeopleWorldSettings(world);
        if (hasMatchingPeopleReadyMarker(world.getWorldFolder().toPath(), metadata) || metadata == null) {
            markPeopleWorldReady(world, metadata);
            return;
        }
        if (!isConfiguredPeopleTemplateReady(resolveTemplateFolder(), metadata)) {
            throw new IllegalStateException("The People template is still preparing. Try again in about a minute.");
        }
        unloadPeopleWorld(world);
        beginPeopleWorld(worldName, blocking, depth + 1);
    }

    /** A thrown marker for "come back later": the template is being rebuilt. */
    private static final class TemplateStillPreparing extends IllegalStateException {
        private TemplateStillPreparing() {
            super("The People template is still preparing. Try again in about a minute.");
        }
    }

    /**
     * The folder work behind one People world: remove stale folders, then copy the template into a
     * staging folder and move it into place whole, so a partial copy is never mistaken for a world.
     * {@link #runIo()} only touches files; it runs on the world IO thread.
     */
    private final class PeopleCreation {
        private final String worldName;
        private final StructureNbtLoader.Metadata metadata;
        private final List<Path> deletions;
        private final Path template;
        private final Path destination;
        private final Path staging;
        private volatile boolean cancelled;

        private PeopleCreation(String worldName, StructureNbtLoader.Metadata metadata, List<Path> deletions,
                               Path template, Path destination, Path staging) {
            this.worldName = worldName;
            this.metadata = metadata;
            this.deletions = List.copyOf(deletions);
            this.template = template;
            this.destination = destination;
            this.staging = staging;
        }

        private boolean needsIo() {
            return !deletions.isEmpty() || template != null;
        }

        private boolean isAbandoned() {
            return cancelled || io.isShuttingDown();
        }

        private void runIo() throws IOException {
            if (isAbandoned()) {
                throw new CancellationException("The preparation of " + worldName + " was abandoned.");
            }
            for (Path stale : deletions) {
                if (!WorldFolders.deleteTree(stale)) {
                    throw new IOException("Could not remove the stale People world at " + stale);
                }
            }
            if (template != null) {
                copyTemplate();
            }
        }

        private void copyTemplate() throws IOException {
            if (metadata == null && !isGeneratedAnvilTemplateReady(template)) {
                throw new IllegalStateException("The configured People template is unavailable or invalid: " + template);
            }
            WorldFolders.deleteTree(staging);
            try {
                WorldFolders.copyTree(template, staging, WorldModule::shouldSkipWorldClonePath, this::isAbandoned);
                if (metadata != null && !hasMatchingPeopleReadyMarker(staging, metadata)) {
                    throw new TemplateStillPreparing();
                }
                WorldFolders.moveIntoPlace(staging, destination);
            } catch (IOException | RuntimeException failure) {
                discardStaging();
                throw failure;
            }
        }

        private void discardStaging() {
            try {
                WorldFolders.deleteTree(staging);
            } catch (IOException cleanupFailure) {
                plugin.getLogger().log(Level.SEVERE, "Could not remove a partial People template copy at " + staging, cleanupFailure);
            }
        }
    }

    /** Queues a main-thread step so at most one world is created per tick, however many copies finish at once. */
    private void postPaced(Runnable task) {
        pacedCompletions.add(task);
        if (pacedDrainScheduled) {
            return;
        }
        pacedDrainScheduled = true;
        mainThread.execute(this::drainOnePacedCompletion);
    }

    private void drainOnePacedCompletion() {
        Runnable task = pacedCompletions.poll();
        if (task != null) {
            try {
                task.run();
            } catch (RuntimeException failure) {
                plugin.getLogger().log(Level.SEVERE, "A queued world completion failed", failure);
            }
        }
        if (pacedCompletions.isEmpty() || shuttingDown) {
            pacedDrainScheduled = false;
            return;
        }
        mainThread.executeLater(this::drainOnePacedCompletion, 1L);
    }

    /** Deletes a world folder on the IO thread; {@code done} (may be null) hears the outcome on the server thread. */
    private void deleteFolderAsync(Path folder, Consumer<Boolean> done) {
        Path safe = deletableWorldPath(folder);
        if (safe == null) {
            if (done != null) done.accept(false);
            return;
        }
        io.submit(() -> WorldFolders.deleteTree(safe)).whenComplete((removed, failure) -> mainThread.execute(() -> {
            if (failure != null) {
                plugin.getLogger().log(Level.SEVERE, "Could not delete private world " + safe, failure);
            }
            if (done != null) done.accept(failure == null && Boolean.TRUE.equals(removed));
        }));
    }

    /** Removes unfinished template copies left by a crash or shutdown; they are never opened as worlds. */
    private void removeLeftoverPeopleCopies() {
        Path dimensions = migratedWorldFolder("placeholder").toPath().getParent();
        io.submit(() -> {
            if (!Files.isDirectory(dimensions)) {
                return null;
            }
            try (var folders = Files.list(dimensions)) {
                for (Path folder : (Iterable<Path>) folders.filter(path -> path.getFileName().toString()
                        .matches("hill_people_[a-f0-9]{12}" + PEOPLE_COPY_SUFFIX))::iterator) {
                    WorldFolders.deleteTree(folder);
                }
            }
            return null;
        }).exceptionally(failure -> {
            plugin.getLogger().log(Level.WARNING, "Could not remove leftover People template copies", failure);
            return null;
        });
    }

    /**
     * A People world takes its spawn from the campus or build region as soon as
     * it opens. Naming that point up front stops Paper searching a newly cloned
     * world for one, which generates terrain on the main thread for seconds.
     */
    private static WorldCreator peopleWorldCreator(String worldName, Path worldFolder) {
        return WorldCreator.name(worldName).forcedSpawnPosition(peopleInitialSpawn(worldFolder), 0.0f, 0.0f);
    }

    static Position peopleInitialSpawn(Path worldFolder) {
        return CampusTemplateMetadata.read(worldFolder)
                .<Position>map(campus -> Position.block(campus.spawn().get(0), campus.spawn().get(1), campus.spawn().get(2)))
                .orElseGet(() -> Position.block(0, BUILD_BASE_Y + 2, 0));
    }

    private void applyPeopleWorldSettings(World world) {
        BuildRegion region = peopleRegion(world.getName(), world);
        double borderCenterX = (region.minX() + region.maxX() + 1) / 2.0;
        double borderCenterZ = (region.minZ() + region.maxZ() + 1) / 2.0;
        double computedSize = Math.max(region.maxX() - region.minX() + 1, region.maxZ() - region.minZ() + 1) + 64.0;
        double configuredMinimum = plugin.getConfig().getDouble("people.world-border-size", 0.0);
        world.getWorldBorder().setCenter(borderCenterX, borderCenterZ);
        world.getWorldBorder().setSize(Math.max(computedSize, configuredMinimum));
        Optional<CampusTemplateMetadata> campus = campusMetadata(world);
        if (campus.isPresent()) {
            world.setSpawnLocation(campus.get().spawnLocation(world));
        } else {
            world.setSpawnLocation(region.centerX(), Math.min(world.getMaxHeight() - 2, region.minY() + 2), region.centerZ());
        }
    }

    private BuildRegion peopleRegion(String worldName, World world) {
        return peopleRegion(worldName, campusMetadata(world), world.getMinHeight(), world.getMaxHeight());
    }

    private BuildRegion peopleRegion(String worldName, Optional<CampusTemplateMetadata> campus, int minHeight,
                                     int maxHeight) {
        if (campus.isPresent()) {
            return campus.get().region(worldName, minHeight, maxHeight);
        }
        StructureNbtLoader.Metadata metadata = resolvePeopleStructureMetadata();
        if (metadata != null) {
            int minX = -Math.floorDiv(metadata.sizeX(), 2);
            int minY = Math.max(minHeight, plugin.getConfig().getInt("people.structure-origin-y", BUILD_BASE_Y));
            int minZ = -Math.floorDiv(metadata.sizeZ(), 2);
            return new BuildRegion(
                    worldName,
                    minX,
                    minY,
                    minZ,
                    minX + metadata.sizeX() - 1,
                    maxHeight - 1,
                    minZ + metadata.sizeZ() - 1
            );
        }
        int radius = plugin.getConfig().getInt("people.build-radius", 256);
        return new BuildRegion(
                worldName,
                -radius,
                Math.max(minHeight, BUILD_BASE_Y),
                -radius,
                radius,
                Math.min(maxHeight - 1, BUILD_BASE_Y + Category.PEOPLE.height()),
                radius
        );
    }

    private void resetPeople(Entry entry) {
        if (!isPeopleRebuildSourceReady()) {
            failReset(entry.id(), new IllegalStateException(
                    "The People template is unavailable or still preparing; the existing entry was preserved."));
            return;
        }
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            if (player.getWorld().getName().equals(entry.worldName())) {
                player.teleport(hubSpawn());
            }
        }
        boolean unloaded = deletePrivateWorld(entry, removed -> rebuildPeopleWorldAfterReset(entry, removed));
        if (!unloaded) {
            failReset(entry.id(), new IllegalStateException(
                    "Private world could not be unloaded and removed: " + entry.worldName()));
        }
    }

    /** Continues a People reset once the old folder is gone: copies a fresh world in the background. */
    private void rebuildPeopleWorldAfterReset(Entry entry, boolean removed) {
        if (!removed) {
            failReset(entry.id(), new IllegalStateException(
                    "Private world could not be unloaded and removed: " + entry.worldName()));
            return;
        }
        try {
            Runnable whenReady = () -> finishPeopleReset(entry);
            Consumer<RuntimeException> whenFailed = failure -> failReset(entry.id(), failure);
            beginPeopleWorld(entry.worldName(), false, 0);
            whenPeopleWorldReady(entry.worldName(), whenReady, whenFailed);
        } catch (RuntimeException exception) {
            failReset(entry.id(), exception);
        }
    }

    private void finishPeopleReset(Entry entry) {
        try {
            World world = Bukkit.getWorld(entry.worldName());
            if (world == null) {
                throw new IllegalStateException("Reset People world is unavailable: " + entry.worldName());
            }
            configureWorld(world);
            applyPeopleWorldSettings(world);
            completeReset(entry.id());
        } catch (RuntimeException exception) {
            failReset(entry.id(), exception);
        }
    }

    private boolean isPeopleRebuildSourceReady() {
        StructureNbtLoader.Metadata metadata = resolvePeopleStructureMetadata();
        if (metadata != null && !isPeopleTemplateReady()) {
            beginPeopleTemplatePreparation();
            return false;
        }
        return metadata != null
                || !plugin.getConfig().getBoolean("people.require-template", true)
                || isPeopleTemplateReady();
    }

    private File resolveTemplateFolder() {
        return serverPath(plugin.getConfig().getString("people.template-folder", "world-templates/hill_people_template"));
    }

    private File resolvePeopleStructureFile() {
        return serverPath(plugin.getConfig().getString("people.structure-file", ""));
    }

    /** Operator-supplied files are named in config.yml, relative to the server folder. */
    private static File serverPath(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        File file = new File(configured);
        if (!file.isAbsolute()) {
            file = new File(Bukkit.getWorldContainer(), configured);
        }
        return file;
    }

    /**
     * Imports the map found in a designated folder before its world loads, and
     * returns the placement supplied with it. Without a map there, the installed
     * world (or the generated fallback) is used unchanged.
     */
    private WorldPlacement installSuppliedWorld(String worldName, String folderSetting, String defaultFolder) {
        File configured = serverPath(plugin.getConfig().getString(folderSetting, defaultFolder));
        if (configured == null) {
            return WorldPlacement.NONE;
        }
        return installSuppliedWorld(worldName, configured.toPath());
    }

    /** Installs a minigame map from its own folder, as a supplied hub map would be, before its world loads. */
    public void installMinigameWorld(String worldName, Path folder) {
        installSuppliedWorld(worldName, folder);
    }

    private WorldPlacement installSuppliedWorld(String worldName, Path folder) {
        if (!SceneryTemplate.isWorldSave(folder)) {
            if (Files.exists(folder)) {
                plugin.getLogger().warning("Ignoring " + folder
                        + ": a supplied map needs level.dat directly inside this folder.");
            }
            return WorldPlacement.NONE;
        }
        WorldPlacement placement = WorldPlacement.read(folder);
        if (Bukkit.getWorld(worldName) != null) {
            return placement;
        }
        if (!worldName.matches("[a-z0-9_]+")) {
            throw new IllegalStateException("Unsupported world name for a supplied map: " + worldName);
        }
        Path container = Bukkit.getWorldContainer().toPath();
        Path retained = container.resolve("replaced-worlds")
                .resolve(worldName + "-" + REPLACED_WORLD_STAMP.format(Instant.now()));
        try {
            if (SceneryTemplate.install(folder, worldName, container.resolve(worldName),
                    migratedWorldFolder(worldName).toPath(), retained,
                    plugin.getDataFolder().toPath().resolve("imported-worlds.yml"))) {
                plugin.getLogger().info("Installed " + worldName + " from " + folder
                        + (Files.isDirectory(retained) ? "; the previous copy is kept at " + retained : ""));
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not install " + worldName + " from " + folder, exception);
        }
        return placement;
    }

    /**
     * The map's own placement, else a position still present in an older
     * config.yml, else the world's spawn. A supplied point with nothing to
     * stand on is refused so a replaced map cannot drop players into the void.
     */
    private Location arrivalPoint(World world, WorldPlacement placement, String legacySetting) {
        Location supplied = placement.spawn().map(pose -> pose.in(world))
                .orElseGet(() -> configuredSpawn(world, legacySetting));
        if (supplied != null) {
            if (hasFloor(supplied)) {
                world.setSpawnLocation(supplied);
                return supplied;
            }
            plugin.getLogger().warning("Ignoring the arrival point for " + world.getName()
                    + ": nothing to stand on at " + supplied.toVector());
        }
        Location spawn = world.getSpawnLocation().clone().add(0.5, 0.1, 0.5);
        if (spawn.getY() < world.getMinHeight() + 2 || spawn.getY() > world.getMaxHeight() - 2) {
            return new Location(world, 0.5, BUILD_BASE_Y + 2, 0.5, 0.0f, 0.0f);
        }
        return spawn;
    }

    private static boolean hasFloor(Location location) {
        World world = location.getWorld();
        int lowest = Math.max(world.getMinHeight(), location.getBlockY() - 4);
        for (int y = location.getBlockY() - 1; y >= lowest; y--) {
            if (!world.getBlockAt(location.getBlockX(), y, location.getBlockZ()).getType().isAir()) {
                return true;
            }
        }
        return false;
    }

    private Location suppliedNpcLocation(String name) {
        WorldPlacement.Pose pose = hubPlacement.npcs().get(name);
        return pose != null ? pose.in(hubWorld) : configuredSpawn(hubWorld, "worlds.hub-npcs." + name);
    }

    private StructureNbtLoader.Metadata resolvePeopleStructureMetadata() {
        if (peopleStructureMetadataResolved) {
            return peopleStructureMetadata;
        }
        peopleStructureMetadataResolved = true;
        File structureFile = resolvePeopleStructureFile();
        if (structureFile == null || !structureFile.isFile()) {
            return null;
        }
        try {
            peopleStructureMetadata = StructureNbtLoader.readMetadata(structureFile.toPath());
            plugin.getLogger().info("Loaded People structure metadata from " + structureFile.getAbsolutePath()
                    + " (" + peopleStructureMetadata.sizeX() + "x"
                    + peopleStructureMetadata.sizeY() + "x"
                    + peopleStructureMetadata.sizeZ() + ", "
                    + peopleStructureMetadata.blockCount() + " blocks).");
        } catch (IOException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not read People structure metadata for People entries", exception);
        }
        return peopleStructureMetadata;
    }

    private boolean isPeopleTemplateReady() {
        StructureNbtLoader.Metadata metadata = resolvePeopleStructureMetadata();
        File templateFolder = resolveTemplateFolder();
        peopleTemplateReady = isConfiguredPeopleTemplateReady(templateFolder, metadata);
        return peopleTemplateReady;
    }

    private boolean isConfiguredPeopleTemplateReady(File templateFolder, StructureNbtLoader.Metadata metadata) {
        if (templateFolder == null || !templateFolder.isDirectory()) {
            return false;
        }
        if (metadata != null) {
            return hasMatchingPeopleReadyMarker(templateFolder.toPath(), metadata);
        }
        // The operator selects the revision by replacing this folder while stopped.
        // Older config files may still contain v19 file counts; they are no longer pins.
        return templateSnapshots.get(templateFolder.toPath()).ready();
    }

    static boolean isGeneratedAnvilTemplateReady(Path templateFolder) {
        Path marker = templateFolder.resolve(PEOPLE_READY_MARKER);
        Path regionFolder = templateFolder.resolve("region");
        Path poiFolder = templateFolder.resolve("poi");
        if (Files.isSymbolicLink(templateFolder)
                || !Files.isDirectory(regionFolder)
                || Files.exists(templateFolder.resolve("dimensions"))) {
            return false;
        }
        try {
            if (Files.exists(marker) && (!Files.isRegularFile(marker)
                    || !Files.readString(marker).trim().equals(GENERATED_READY_MARKER))) {
                return false;
            }
            // Bounds/spawn are optional for generic worlds, but malformed supplied
            // metadata must not be accepted before an owner-requested reset.
            CampusTemplateMetadata.read(templateFolder);
            return hasValidAnvilFiles(regionFolder, true)
                    && (!Files.exists(poiFolder) || hasValidAnvilFiles(poiFolder, false));
        } catch (IOException | IllegalStateException exception) {
            return false;
        }
    }

    private static boolean hasValidAnvilFiles(Path folder, boolean required) throws IOException {
        if (!Files.isDirectory(folder) || Files.isSymbolicLink(folder)) {
            return false;
        }
        try (var paths = Files.list(folder)) {
            List<Path> regionFiles = paths
                    .filter(path -> path.getFileName().toString().matches("r\\.-?\\d+\\.-?\\d+\\.mca"))
                    .toList();
            if (required && regionFiles.isEmpty()) {
                return false;
            }
            for (Path regionFile : regionFiles) {
                if (!Files.isRegularFile(regionFile) || Files.isSymbolicLink(regionFile)
                        || Files.size(regionFile) < 8_192L) {
                    return false;
                }
            }
            return true;
        }
    }

    private void beginPeopleTemplatePreparation() {
        StructureNbtLoader.Metadata metadata = resolvePeopleStructureMetadata();
        File templateFolder = resolveTemplateFolder();
        if (metadata == null || templateFolder == null) {
            return;
        }
        if (isPeopleTemplateReady() || peopleTemplatePreparing) {
            return;
        }
        peopleTemplatePreparing = true;
        peopleTemplateBuildStartedAtMillis = System.currentTimeMillis();
        Bukkit.getScheduler().runTask(plugin, () -> preparePeopleTemplateWorld(metadata, templateFolder.toPath()));
    }

    private void preparePeopleTemplateWorld(StructureNbtLoader.Metadata metadata, Path templateFolder) {
        List<Path> deletions = new ArrayList<>();
        if (isStalePeopleWorld(templateFolder, metadata)) {
            addDeletion(deletions, templateFolder);
        }
        World loadedBuildWorld = Bukkit.getWorld(PEOPLE_TEMPLATE_BUILD_WORLD);
        if (loadedBuildWorld != null) {
            unloadPeopleWorld(loadedBuildWorld);
        }
        addDeletion(deletions, locateWorldFolder(PEOPLE_TEMPLATE_BUILD_WORLD, loadedBuildWorld));
        addDeletion(deletions, new File(Bukkit.getWorldContainer(), PEOPLE_TEMPLATE_BUILD_WORLD).toPath());
        addDeletion(deletions, migratedWorldFolder(PEOPLE_TEMPLATE_BUILD_WORLD).toPath());
        io.submit(() -> {
            boolean allRemoved = true;
            for (Path folder : deletions) {
                allRemoved &= WorldFolders.deleteTree(folder);
            }
            return allRemoved;
        }).whenComplete((allRemoved, failure) -> mainThread.execute(() -> {
            if (failure != null || !Boolean.TRUE.equals(allRemoved)) {
                plugin.getLogger().log(Level.WARNING, "Some old People template build folders could not be removed.", failure);
            }
            startPeopleTemplateImport(metadata, templateFolder);
        }));
    }

    private void startPeopleTemplateImport(StructureNbtLoader.Metadata metadata, Path templateFolder) {
        if (shuttingDown) {
            peopleTemplatePreparing = false;
            return;
        }
        try {
            World buildWorld = loadVoidWorld(PEOPLE_TEMPLATE_BUILD_WORLD);
            configureWorld(buildWorld);
            applyPeopleWorldSettings(buildWorld);
            BuildRegion region = peopleRegion(PEOPLE_TEMPLATE_BUILD_WORLD, buildWorld);
            int blocksPerTick = Math.max(1_000, plugin.getConfig().getInt(
                    "people.structure-import-blocks-per-tick",
                    plugin.getConfig().getInt("people.import-blocks-per-tick", 12_000)
            ));
            long maxNanosPerTick = Math.max(1L,
                    plugin.getConfig().getLong("people.structure-import-max-millis-per-tick", 10L)) * 1_000_000L;
            new PeopleStructureImportTask(
                    buildWorld,
                    metadata,
                    region,
                    blocksPerTick,
                    maxNanosPerTick,
                    loadedMetadata -> finalizePeopleTemplate(buildWorld, loadedMetadata, templateFolder),
                    () -> {
                        peopleTemplatePreparing = false;
                        plugin.getLogger().severe("People template import failed. The template was not prepared.");
                    }
            ).runTaskTimer(plugin, 1L, 1L);
            plugin.getLogger().info("Preparing cached People template from structure file using "
                    + metadata.blockCount() + " blocks at " + blocksPerTick + " blocks/tick.");
        } catch (IOException | RuntimeException exception) {
            peopleTemplatePreparing = false;
            plugin.getLogger().log(Level.SEVERE, "Could not start cached People template preparation", exception);
        }
    }

    /** Saves the built template world here, then copies it into the template folder on the IO thread. */
    private void finalizePeopleTemplate(World templateWorld, StructureNbtLoader.Metadata metadata, Path templateFolder) {
        Path buildWorldPath = templateWorld.getWorldFolder().toPath();
        Path safeTemplate = deletableWorldPath(templateFolder);
        try {
            alignPeopleSpawn(templateWorld);
            templateWorld.save();
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save the cached People template world", exception);
            finishPeopleTemplate(templateWorld, buildWorldPath, metadata, templateFolder);
            return;
        }
        io.submit(() -> {
            if (safeTemplate != null) {
                WorldFolders.deleteTree(safeTemplate);
            }
            WorldFolders.copyTree(buildWorldPath, templateFolder, WorldModule::shouldSkipWorldClonePath, io::isShuttingDown);
            writePeopleReadyMarker(templateFolder, metadata);
            return null;
        }).whenComplete((ignored, failure) -> mainThread.execute(() -> {
            if (failure == null) {
                long durationMillis = Math.max(0L, System.currentTimeMillis() - peopleTemplateBuildStartedAtMillis);
                plugin.getLogger().info("Prepared cached People template at " + templateFolder
                        + " in " + durationMillis + "ms.");
            } else {
                plugin.getLogger().log(Level.SEVERE, "Could not finalize cached People template at " + templateFolder, failure);
            }
            finishPeopleTemplate(templateWorld, buildWorldPath, metadata, templateFolder);
        }));
    }

    private void finishPeopleTemplate(World templateWorld, Path buildWorldPath, StructureNbtLoader.Metadata metadata,
                                      Path templateFolder) {
        unloadPeopleWorld(templateWorld);
        deleteFolderAsync(buildWorldPath, null);
        peopleTemplatePreparing = false;
        invalidateTemplateCaches();
        peopleTemplateReady = hasMatchingPeopleReadyMarker(templateFolder, metadata);
    }

    private void markPeopleWorldReady(World world, StructureNbtLoader.Metadata metadata) {
        alignPeopleSpawn(world);
        writePeopleReadyMarker(world.getWorldFolder().toPath(), metadata);
        readyPeopleWorlds.add(world.getName());
        waitingPeopleWorldFailures.remove(world.getName());
        List<Runnable> callbacks = waitingPeopleWorldCallbacks.remove(world.getName());
        if (callbacks == null) {
            return;
        }
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "People-world ready callback failed for " + world.getName(), exception);
            }
        }
    }

    private void alignPeopleSpawn(World world) {
        Optional<CampusTemplateMetadata> campus = campusMetadata(world);
        if (campus.isPresent()) {
            world.setSpawnLocation(campus.get().spawnLocation(world));
            return;
        }
        BuildRegion region = peopleRegion(world.getName(), world);
        int centerX = region.centerX();
        int centerZ = region.centerZ();
        int spawnY = Math.max(region.minY() + 2, world.getHighestBlockYAt(centerX, centerZ) + 2);
        world.setSpawnLocation(centerX, Math.min(world.getMaxHeight() - 2, spawnY), centerZ);
    }

    private Optional<CampusTemplateMetadata> campusMetadata(World world) {
        return campusMetadata.computeIfAbsent(world.getUID(), ignored ->
                CampusTemplateMetadata.read(world.getWorldFolder().toPath()));
    }

    public Optional<BuildRegion> campusChartRegion(World world) {
        return campusMetadata(world).map(metadata ->
                metadata.region(world.getName(), world.getMinHeight(), world.getMaxHeight()));
    }

    /** Older entries keep navigation even while the operator replaces the creation template. */
    public List<BuildingCatalog.Building> campusBuildings(World world) {
        if (world == null) {
            return List.of();
        }
        return campusBuildingLists.get(world.getWorldFolder().toPath());
    }

    private static List<BuildingCatalog.Building> loadCampusBuildings(Path worldFolder) {
        try {
            return BuildingCatalog.read(worldFolder).buildings();
        } catch (IllegalStateException exception) {
            return List.of();
        }
    }

    private void writePeopleReadyMarker(Path worldFolder, StructureNbtLoader.Metadata metadata) {
        try {
            Files.writeString(worldFolder.resolve(PEOPLE_READY_MARKER), readyMarkerValue(metadata));
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not write People-world ready marker in " + worldFolder, exception);
        }
    }

    private boolean hasMatchingPeopleReadyMarker(Path worldFolder, StructureNbtLoader.Metadata metadata) {
        Path marker = worldFolder.resolve(PEOPLE_READY_MARKER);
        if (!Files.isRegularFile(marker)) {
            return metadata == null;
        }
        if (metadata == null) {
            return true;
        }
        try {
            return Files.readString(marker).trim().equals(readyMarkerValue(metadata));
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not read People-world ready marker in " + worldFolder, exception);
            return false;
        }
    }

    private static String readyMarkerValue(StructureNbtLoader.Metadata metadata) {
        if (metadata == null) {
            return GENERATED_READY_MARKER;
        }
        return metadata.sizeX() + "," + metadata.sizeY() + "," + metadata.sizeZ() + "," + metadata.blockCount();
    }

    private World loadVoidWorld(String name) {
        World world = Bukkit.getWorld(name);
        if (world == null) {
            // An empty world has no spawn to find; the search costs seconds on a first start.
            world = WorldCreator.name(name)
                    .generator(voidGenerator)
                    .generateStructures(false)
                    .forcedSpawnPosition(Position.block(0, BUILD_BASE_Y + 2, 0), 0.0f, 0.0f)
                    .createWorld();
        }
        if (world == null) {
            throw new IllegalStateException("Could not create world " + name);
        }
        return world;
    }

    private World loadSurvivalWorld(String name, World.Environment environment) {
        World world = Bukkit.getWorld(name);
        if (world == null) {
            world = WorldCreator.name(name)
                    .environment(environment)
                    .generateStructures(true)
                    .seed(survivalSeed)
                    .createWorld();
        }
        if (world == null) {
            throw new IllegalStateException("Could not create survival world " + name);
        }
        return world;
    }

    private long loadOrCreateSurvivalSeed() {
        if (plugin.getConfig().contains("survival.seed")) {
            return plugin.getConfig().getLong("survival.seed");
        }
        Path seedFile = plugin.getDataFolder().toPath().resolve("survival-seed.txt");
        if (Files.isRegularFile(seedFile)) {
            try {
                return Long.parseLong(Files.readString(seedFile, StandardCharsets.UTF_8).trim());
            } catch (IOException | NumberFormatException exception) {
                throw new IllegalStateException("Could not read persistent survival seed from " + seedFile, exception);
            }
        }
        long seed;
        do {
            seed = new SecureRandom().nextLong();
        } while (seed == 0L);
        Path temporary = null;
        try {
            Files.createDirectories(seedFile.getParent());
            temporary = Files.createTempFile(seedFile.getParent(), "survival-seed-", ".tmp");
            Files.writeString(temporary, Long.toString(seed) + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, seedFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, seedFile, StandardCopyOption.REPLACE_EXISTING);
            }
            plugin.getLogger().info("Generated and persisted a random survival seed.");
            return seed;
        } catch (IOException exception) {
            throw new IllegalStateException("Could not persist random survival seed to " + seedFile, exception);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // The target seed is already durable; a stale temp file is harmless.
                }
            }
        }
    }

    /** Package-private so tests can run the creation sequence without the server registries. */
    void configureWorld(World world) {
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.KEEP_INVENTORY, true);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setTime(6_000L);
        world.setStorm(false);
        world.setThundering(false);
    }

    private void configureSurvivalWorld(World world) {
        world.setDifficulty(survivalDifficulty());
        world.setGameRule(GameRules.SPAWN_MOBS, true);
        world.setGameRule(GameRules.SPAWN_MONSTERS, true);
        world.setGameRule(GameRules.MOB_GRIEFING, plugin.getConfig().getBoolean("survival.mob-griefing", true));
        world.setGameRule(GameRules.KEEP_INVENTORY, plugin.getConfig().getBoolean("survival.keep-inventory", false));
        world.setGameRule(GameRules.ADVANCE_TIME, true);
        world.setGameRule(GameRules.ADVANCE_WEATHER, true);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, true);
        world.setGameRule(GameRules.FIRE_DAMAGE, true);
        world.setGameRule(GameRules.FALL_DAMAGE, true);
        world.setGameRule(GameRules.DROWNING_DAMAGE, true);
        world.setGameRule(GameRules.FREEZE_DAMAGE, true);
        world.setGameRule(GameRules.TNT_EXPLODES, true);
        world.setGameRule(GameRules.PVP, plugin.getConfig().getBoolean("survival.pvp", true));
        world.setPVP(plugin.getConfig().getBoolean("survival.pvp", true));
    }

    private Difficulty survivalDifficulty() {
        String configured = plugin.getConfig().getString("survival.difficulty", "NORMAL");
        try {
            return Difficulty.valueOf(configured.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            plugin.getLogger().warning("Invalid survival.difficulty '" + configured + "'; using NORMAL.");
            return Difficulty.NORMAL;
        }
    }

    private static boolean sameWorld(World left, World right) {
        return left != null && right != null && left.getName().equals(right.getName());
    }

    private void buildAuthenticationLobby() {
        int y = BUILD_BASE_Y;
        fill(authenticationWorld, -8, y, -8, 8, y, 8, Material.POLISHED_DEEPSLATE);
        fill(authenticationWorld, -8, y + 1, -8, 8, y + 5, -8, Material.TINTED_GLASS);
        fill(authenticationWorld, -8, y + 1, 8, 8, y + 5, 8, Material.TINTED_GLASS);
        fill(authenticationWorld, -8, y + 1, -7, -8, y + 5, 7, Material.TINTED_GLASS);
        fill(authenticationWorld, 8, y + 1, -7, 8, y + 5, 7, Material.TINTED_GLASS);
        fill(authenticationWorld, -8, y + 6, -8, 8, y + 6, 8, Material.COPPER_BLOCK);
        authenticationWorld.setSpawnLocation(0, y + 2, 0);
    }

    private void buildFallbackHub() {
        int y = BUILD_BASE_Y;
        fill(hubWorld, -25, y, -25, 25, y, 25, Material.SMOOTH_QUARTZ);
        fill(hubWorld, -25, y + 1, -25, 25, y + 8, -25, Material.QUARTZ_BRICKS);
        fill(hubWorld, -25, y + 1, 25, 25, y + 8, 25, Material.QUARTZ_BRICKS);
        fill(hubWorld, -25, y + 1, -24, -25, y + 8, 24, Material.QUARTZ_BRICKS);
        fill(hubWorld, 25, y + 1, -24, 25, y + 8, 24, Material.QUARTZ_BRICKS);
        for (int x = -21; x <= 21; x += 7) {
            fill(hubWorld, x, y + 1, -24, x, y + 7, -24, Material.WAXED_COPPER_BLOCK);
            fill(hubWorld, x, y + 1, 24, x, y + 7, 24, Material.WAXED_COPPER_BLOCK);
        }
        fill(hubWorld, -4, y + 1, -4, 4, y + 1, 4, Material.DEEPSLATE_TILES);
        fill(hubWorld, -2, y + 2, -1, 2, y + 5, 1, Material.COPPER_BLOCK);
        hubWorld.setSpawnLocation(0, y + 2, 15);
    }

    private void buildPeopleFallback(World world) {
        int radius = plugin.getConfig().getInt("people.build-radius", 256);
        fill(world, -radius, BUILD_BASE_Y - 3, -radius, radius, BUILD_BASE_Y - 3, radius, Material.STONE);
        fill(world, -radius, BUILD_BASE_Y - 2, -radius, radius, BUILD_BASE_Y - 1, radius, Material.DIRT);
        fill(world, -radius, BUILD_BASE_Y, -radius, radius, BUILD_BASE_Y, radius, Material.GRASS_BLOCK);
        for (int coordinate = -radius; coordinate <= radius; coordinate += 32) {
            fill(world, coordinate, BUILD_BASE_Y + 1, -radius, coordinate + 2, BUILD_BASE_Y + 1, radius, Material.LIGHT_GRAY_CONCRETE);
            fill(world, -radius, BUILD_BASE_Y + 1, coordinate, radius, BUILD_BASE_Y + 1, coordinate + 2, Material.LIGHT_GRAY_CONCRETE);
        }
    }

    private void preparePlot(World world, Category category, BuildRegion region) {
        if (category == Category.JOURNEY) {
            fill(world, region.minX(), BUILD_BASE_Y - 2, region.minZ(), region.maxX(), BUILD_BASE_Y - 2, region.maxZ(), Material.STONE);
            fill(world, region.minX(), BUILD_BASE_Y - 1, region.minZ(), region.maxX(), BUILD_BASE_Y - 1, region.maxZ(), Material.DIRT);
            fill(world, region.minX(), BUILD_BASE_Y, region.minZ(), region.maxX(), BUILD_BASE_Y, region.maxZ(), Material.GRASS_BLOCK);
            outline(world, region.minX(), BUILD_BASE_Y + 1, region.minZ(), region.maxX(), region.maxZ(), Material.YELLOW_CONCRETE);
        } else if (category == Category.PLACE) {
            fill(world, region.minX(), BUILD_BASE_Y, region.minZ(), region.maxX(), BUILD_BASE_Y, region.maxZ(), Material.SMOOTH_STONE);
            fill(world, region.minX(), BUILD_BASE_Y + 1, region.minZ(), region.maxX(), BUILD_BASE_Y + 9, region.minZ(), Material.QUARTZ_BRICKS);
            fill(world, region.minX(), BUILD_BASE_Y + 1, region.maxZ(), region.maxX(), BUILD_BASE_Y + 9, region.maxZ(), Material.QUARTZ_BRICKS);
            fill(world, region.minX(), BUILD_BASE_Y + 1, region.minZ(), region.minX(), BUILD_BASE_Y + 9, region.maxZ(), Material.QUARTZ_BRICKS);
            fill(world, region.maxX(), BUILD_BASE_Y + 1, region.minZ(), region.maxX(), BUILD_BASE_Y + 9, region.maxZ(), Material.QUARTZ_BRICKS);
            fill(world, region.minX(), BUILD_BASE_Y + 10, region.minZ(), region.maxX(), BUILD_BASE_Y + 10, region.maxZ(), Material.SMOOTH_QUARTZ);
            fill(world, region.centerX() - 1, BUILD_BASE_Y + 1, region.minZ(), region.centerX() + 1, BUILD_BASE_Y + 3, region.minZ(), Material.AIR);
        }
    }

    private static boolean isNearlyEmpty(World world) {
        Location spawn = world.getSpawnLocation();
        int solid = 0;
        for (int x = spawn.getBlockX() - 8; x <= spawn.getBlockX() + 8; x++) {
            for (int z = spawn.getBlockZ() - 8; z <= spawn.getBlockZ() + 8; z++) {
                if (!world.getBlockAt(x, spawn.getBlockY() - 1, z).getType().isAir()) {
                    solid++;
                }
            }
        }
        return solid < 8;
    }

    private static void fill(World world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Material material) {
        int worldMinY = world.getMinHeight();
        int worldMaxY = world.getMaxHeight() - 1;
        BlockData blockData = material.createBlockData();
        for (int x = Math.min(minX, maxX); x <= Math.max(minX, maxX); x++) {
            for (int y = Math.max(worldMinY, Math.min(minY, maxY)); y <= Math.min(worldMaxY, Math.max(minY, maxY)); y++) {
                for (int z = Math.min(minZ, maxZ); z <= Math.max(minZ, maxZ); z++) {
                    Block block = world.getBlockAt(x, y, z);
                    block.setBlockData(blockData, false);
                }
            }
        }
    }

    private static void outline(World world, int minX, int y, int minZ, int maxX, int maxZ, Material material) {
        fill(world, minX, y, minZ, maxX, y, minZ, material);
        fill(world, minX, y, maxZ, maxX, y, maxZ, material);
        fill(world, minX, y, minZ, minX, y, maxZ, material);
        fill(world, maxX, y, minZ, maxX, y, maxZ, material);
    }

    static boolean shouldSkipWorldClonePath(Path relative) {
        String name = relative.getFileName() == null ? "" : relative.getFileName().toString();
        String root = relative.getNameCount() == 0 ? "" : relative.getName(0).toString();
        return Set.of("playerdata", "players", "stats", "advancements").contains(root)
                || name.equals("uid.dat")
                || name.equals("session.lock")
                || name.equals("level.dat")
                || name.equals("level.dat_old")
                || relative.equals(Path.of("data", "paper", "metadata.dat"));
    }

    private void deleteMigratedHubImport(Path target, String hubName) {
        Path worldContainer = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Path normalized = target.toAbsolutePath().normalize();
        Path expected = worldContainer.resolve(hubName).normalize();
        Path migrated = migratedWorldFolder(hubName).toPath().toAbsolutePath().normalize();
        boolean safeName = hubName.startsWith("hill_") && hubName.matches("[a-z0-9_]+$");
        if (!safeName
                || !normalized.equals(expected)
                || !normalized.startsWith(worldContainer)
                || normalized.equals(migrated)
                || !Files.isDirectory(migrated)
                || !Files.isRegularFile(normalized.resolve("level.dat"))) {
            return;
        }
        try (var paths = Files.walk(normalized)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
            plugin.getLogger().info("Removed completed legacy world import at " + normalized);
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not remove migrated world import " + normalized, exception);
        }
    }

    private Location configuredSpawn(World world, String path) {
        if (!plugin.getConfig().isConfigurationSection(path)) {
            return null;
        }
        if (!plugin.getConfig().contains(path + ".x")
                || !plugin.getConfig().contains(path + ".y")
                || !plugin.getConfig().contains(path + ".z")) {
            return null;
        }
        return new Location(
                world,
                plugin.getConfig().getDouble(path + ".x"),
                plugin.getConfig().getDouble(path + ".y"),
                plugin.getConfig().getDouble(path + ".z"),
                (float) plugin.getConfig().getDouble(path + ".yaw", 0.0),
                (float) plugin.getConfig().getDouble(path + ".pitch", 0.0)
        );
    }

    /**
     * The normalized path of a private world folder that is safe to delete, or null (logged) when
     * the path is outside the world container or is not a private campus or building folder.
     * Reads server state, so call it on the server thread; the deletion itself may run anywhere.
     */
    private Path deletableWorldPath(Path target) {
        Path worldContainer = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Path normalized = target.toAbsolutePath().normalize();
        String folderName = normalized.getFileName().toString();
        if (!normalized.startsWith(worldContainer)
                || !(folderName.startsWith("hill_people_") || folderName.matches("hill_place_[a-f0-9]{12}(?:_reset_[a-f0-9]{8})?"))) {
            plugin.getLogger().severe("Refused to delete unexpected world path: " + normalized);
            return null;
        }
        return normalized;
    }

    /** Blocking delete for the competition Place paths, which still run on the server thread. */
    private boolean deleteDirectorySafely(Path target) {
        Path normalized = deletableWorldPath(target);
        if (normalized == null) {
            return false;
        }
        try {
            return WorldFolders.deleteTree(normalized);
        } catch (IOException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not delete private world " + normalized, exception);
            return false;
        }
    }

    private Path locateWorldFolder(String worldName, World loadedWorld) {
        if (loadedWorld != null) {
            return loadedWorld.getWorldFolder().toPath();
        }
        File direct = new File(Bukkit.getWorldContainer(), worldName);
        if (direct.exists()) {
            return direct.toPath();
        }
        return migratedWorldFolder(worldName).toPath();
    }

    private File migratedWorldFolder(String worldName) {
        World primary = Bukkit.getWorlds().getFirst();
        File primaryLevelRoot = new File(Bukkit.getWorldContainer(), primary.getName());
        return new File(primaryLevelRoot, "dimensions/minecraft/" + worldName);
    }

    static Path peopleTemplateCloneDestination(Path legacyWorldFolder, Path migratedWorldFolder) {
        return migratedWorldFolder;
    }

    public record Allocation(String worldName, BuildRegion region, int allocationIndex, List<BuildRegion> editableRegions) {
        public Allocation { editableRegions = List.copyOf(editableRegions); }
        public Allocation(String worldName, BuildRegion region, int allocationIndex) {
            this(worldName, region, allocationIndex, List.of(region));
        }
    }

    private final class PeopleStructureImportTask extends BukkitRunnable {
        private final ImportSuccess onSuccess;
        private final Runnable onFailure;
        private final World world;
        private final StructureNbtLoader loader;
        private final int blocksPerTick;
        private final long maxNanosPerTick;

        private PeopleStructureImportTask(
                World world,
                StructureNbtLoader.Metadata metadata,
                BuildRegion region,
                int blocksPerTick,
                long maxNanosPerTick,
                ImportSuccess onSuccess,
                Runnable onFailure
        ) throws IOException {
            this.world = world;
            this.loader = StructureNbtLoader.open(metadata.source(), world, region.minX(), region.minY(), region.minZ());
            this.blocksPerTick = blocksPerTick;
            this.maxNanosPerTick = maxNanosPerTick;
            this.onSuccess = onSuccess;
            this.onFailure = onFailure;
        }

        @Override
        public void run() {
            try {
                loader.importNextBlocks(blocksPerTick, maxNanosPerTick);
                if (!loader.isFinished()) {
                    return;
                }
                loader.close();
                world.save();
                onSuccess.complete(loader.metadata());
                cancel();
            } catch (Exception exception) {
                try {
                    loader.close();
                } catch (IOException ignored) {
                }
                plugin.getLogger().log(Level.SEVERE, "People structure import failed for " + world.getName(), exception);
                onFailure.run();
                cancel();
            }
        }
    }

    @FunctionalInterface
    private interface ImportSuccess {
        void complete(StructureNbtLoader.Metadata metadata) throws Exception;
    }

    private final class RegionClearTask extends BukkitRunnable {
        private static final int BLOCKS_PER_TICK = 8_000;
        private final UUID entryId;
        private final World world;
        private final Category category;
        private final BuildRegion region;
        private int x;
        private int y;
        private int z;

        private RegionClearTask(UUID entryId, World world, Category category, BuildRegion region) {
            this.entryId = entryId;
            this.world = world;
            this.category = category;
            this.region = region;
            this.x = region.minX();
            this.y = region.minY();
            this.z = region.minZ();
        }

        @Override
        public void run() {
            int changed = 0;
            try {
                while (changed < BLOCKS_PER_TICK) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                    changed++;
                    z++;
                    if (z > region.maxZ()) {
                        z = region.minZ();
                        y++;
                    }
                    if (y > region.maxY()) {
                        y = region.minY();
                        x++;
                    }
                    if (x > region.maxX()) {
                        preparePlot(world, category, region);
                        cancel();
                        completeReset(entryId);
                        return;
                    }
                }
            } catch (RuntimeException exception) {
                cancel();
                failReset(entryId, exception);
            }
        }
    }

    private void completeReset(UUID entryId) {
        ResetOperation operation = resetOperations.remove(entryId);
        if (operation == null) {
            return;
        }
        for (ResetCallback callback : operation.callbacks) {
            try {
                callback.completion.run();
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Reset completion callback failed for " + entryId, exception);
            }
        }
    }

    private void failReset(UUID entryId, RuntimeException exception) {
        ResetOperation operation = resetOperations.remove(entryId);
        if (operation == null) {
            return;
        }
        plugin.getLogger().log(Level.SEVERE, "Reset failed for entry " + entryId, exception);
        for (ResetCallback callback : operation.callbacks) {
            try {
                callback.failure.accept(exception);
            } catch (RuntimeException callbackException) {
                plugin.getLogger().log(Level.WARNING,
                        "Reset failure callback failed for " + entryId, callbackException);
            }
        }
    }

    private static final class ResetOperation {
        private final List<ResetCallback> callbacks = new ArrayList<>();

        private ResetOperation(Runnable completion, Consumer<RuntimeException> failure) {
            callbacks.add(new ResetCallback(completion, failure));
        }
    }

    private record ResetCallback(Runnable completion, Consumer<RuntimeException> failure) {
    }
}
