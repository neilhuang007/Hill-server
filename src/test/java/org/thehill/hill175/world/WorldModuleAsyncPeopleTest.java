package org.thehill.hill175.world;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.WorldCreator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** The personal campus lifecycle: nothing heavy runs on the server thread, one job per world name. */
final class WorldModuleAsyncPeopleTest {
    private Path server;
    private Path template;
    private JavaPlugin plugin;
    private World primary;
    private final WorldTestSupport.ManualExecutor ioThread = new WorldTestSupport.ManualExecutor();
    private final WorldTestSupport.ManualMainThread serverThread = new WorldTestSupport.ManualMainThread();
    private final Map<String, World> createdWorlds = new HashMap<>();
    private final AtomicInteger createWorldCalls = new AtomicInteger();

    @TempDir
    Path runtime;

    @BeforeEach
    void prepareServerFolder() throws IOException {
        server = Files.createDirectories(runtime.resolve("server"));
        template = Files.createDirectories(runtime.resolve("world-templates").resolve("hill_people_template"));
        Files.write(Files.createDirectories(template.resolve("region")).resolve("r.0.0.mca"), new byte[8_192]);
        Files.writeString(template.resolve(CampusTemplateMetadata.FILE_NAME), """
                block-bounds: [-576, 18, -1600, 1407, 319, 415]
                spawn: [228, 91, 154]
                """);
        YamlConfiguration config = new YamlConfiguration();
        config.set("people.template-folder", template.toString());
        plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(runtime.toFile());
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        primary = mock(World.class);
        when(primary.getName()).thenReturn("world");
    }

    private WorldModule newModule() {
        WorldModule worlds = org.mockito.Mockito.spy(new WorldModule(plugin, new WorldIo(ioThread), serverThread));
        // Game rules need the server's registries, which a unit test does not have.
        org.mockito.Mockito.doNothing().when(worlds).configureWorld(any(World.class));
        return worlds;
    }

    private static String worldNameOf(UUID entryId) {
        return "hill_people_" + entryId.toString().replace("-", "").substring(0, 12);
    }

    private Path migratedFolder(String worldName) {
        return server.resolve("world").resolve("dimensions").resolve("minecraft").resolve(worldName);
    }

    private World peopleWorld(String worldName) {
        World world = mock(World.class);
        when(world.getName()).thenReturn(worldName);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.getWorldFolder()).thenReturn(migratedFolder(worldName).toFile());
        when(world.getMinHeight()).thenReturn(-64);
        when(world.getMaxHeight()).thenReturn(320);
        when(world.getPlayers()).thenReturn(List.of());
        when(world.getWorldBorder()).thenReturn(mock(WorldBorder.class));
        return world;
    }

    private void stubBukkit(org.mockito.MockedStatic<Bukkit> bukkit) {
        bukkit.when(Bukkit::getWorldContainer).thenReturn(server.toFile());
        bukkit.when(Bukkit::getWorlds).thenReturn(List.of(primary));
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        org.bukkit.UnsafeValues unsafe = mock(org.bukkit.UnsafeValues.class);
        when(unsafe.getMainLevelName()).thenReturn("world");
        bukkit.when(Bukkit::getUnsafe).thenReturn(unsafe);
        bukkit.when(() -> Bukkit.getWorld(any(String.class))).thenAnswer(call -> createdWorlds.get(call.<String>getArgument(0)));
        bukkit.when(() -> Bukkit.createWorld(any(WorldCreator.class))).thenAnswer(call -> {
            createWorldCalls.incrementAndGet();
            String name = call.<WorldCreator>getArgument(0).name();
            World world = peopleWorld(name);
            createdWorlds.put(name, world);
            return world;
        });
    }

    @Test
    void allocatingACampusReturnsAtOnceAndLeavesTheCopyToTheIoThread() {
        WorldModule worlds = newModule();
        UUID entryId = UUID.randomUUID();
        String worldName = worldNameOf(entryId);
        AtomicInteger readyCalls = new AtomicInteger();
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);

            WorldModule.Allocation allocation = worlds.allocate(Category.PEOPLE, 0, entryId);

            assertEquals(worldName, allocation.worldName());
            assertEquals(-576, allocation.region().minX(), "the region comes from the template metadata, not from a world");
            assertEquals(0, createWorldCalls.get(), "no world is created while allocating");
            assertFalse(Files.exists(migratedFolder(worldName)), "no files are copied on the calling thread");
            assertEquals(1, ioThread.pending());
            assertTrue(worlds.isPeopleWorldProvisioning(worldName));
            assertFalse(worlds.isPeopleWorldReady(worldName));
            worlds.whenPeopleWorldReady(worldName, readyCalls::incrementAndGet);

            ioThread.runAll();
            assertTrue(Files.isRegularFile(migratedFolder(worldName).resolve(CampusTemplateMetadata.FILE_NAME)),
                    "the IO thread copied the template into place");
            assertEquals(0, createWorldCalls.get(), "creating the world waits for the server thread");
            assertEquals(0, readyCalls.get());

            serverThread.runAll();
            assertEquals(1, createWorldCalls.get());
            assertTrue(worlds.isPeopleWorldReady(worldName));
            assertFalse(worlds.isPeopleWorldProvisioning(worldName));
            assertEquals(1, readyCalls.get(), "whenPeopleWorldReady callbacks fire after the world opens");
        }
    }

    @Test
    void aSecondRequestForTheSameWorldDoesNotStartASecondCopy() {
        WorldModule worlds = newModule();
        UUID entryId = UUID.randomUUID();
        String worldName = worldNameOf(entryId);
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);
            WorldModule.Allocation allocation = worlds.allocate(Category.PEOPLE, 0, entryId);
            Entry entry = new Entry(entryId, Category.PEOPLE, Set.of("owner"), worldName, allocation.region(), 0);

            worlds.ensureEntryWorld(entry);
            worlds.ensureEntryWorld(entry);

            assertEquals(1, ioThread.pending(), "one job per world name");
        }
    }

    @Test
    void severalFinishedCopiesCreateAtMostOneWorldPerTick() {
        WorldModule worlds = newModule();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);
            worlds.allocate(Category.PEOPLE, 0, first);
            worlds.allocate(Category.PEOPLE, 0, second);
            assertEquals(2, ioThread.pending());
            ioThread.runAll();

            serverThread.runTick();
            assertEquals(0, createWorldCalls.get(), "finishing a copy only schedules the world creation");
            serverThread.runTick();
            assertEquals(1, createWorldCalls.get());
            serverThread.runTick();
            assertEquals(2, createWorldCalls.get());
            assertTrue(worlds.isPeopleWorldReady(worldNameOf(first)));
            assertTrue(worlds.isPeopleWorldReady(worldNameOf(second)));
        }
    }

    @Test
    void aFailedCopyNeverOpensAWorldAndTellsTheWaitingOwner() throws IOException {
        WorldModule worlds = newModule();
        UUID entryId = UUID.randomUUID();
        String worldName = worldNameOf(entryId);
        AtomicInteger readyCalls = new AtomicInteger();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);
            worlds.allocate(Category.PEOPLE, 0, entryId);
            worlds.whenPeopleWorldReady(worldName, readyCalls::incrementAndGet, failure::set);
            Files.delete(template.resolve("region").resolve("r.0.0.mca"));

            ioThread.runAll();
            serverThread.runAll();

            assertNotNull(failure.get(), "the failure handler is told");
            assertInstanceOf(IllegalStateException.class, failure.get());
            assertEquals(0, readyCalls.get());
            assertEquals(0, createWorldCalls.get(), "a failed copy is never adopted as a world");
            assertFalse(Files.exists(migratedFolder(worldName)), "no partial copy is left in place");
            assertFalse(Files.exists(migratedFolder(worldName + "_copying")), "the staging folder is cleaned up");
            assertFalse(worlds.isPeopleWorldProvisioning(worldName));
            assertFalse(worlds.isPeopleWorldReady(worldName));
        }
    }

    @Test
    void deletingACampusWhileItsCopyIsQueuedAbandonsTheCopy() {
        WorldModule worlds = newModule();
        UUID entryId = UUID.randomUUID();
        String worldName = worldNameOf(entryId);
        AtomicInteger readyCalls = new AtomicInteger();
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);
            WorldModule.Allocation allocation = worlds.allocate(Category.PEOPLE, 0, entryId);
            Entry entry = new Entry(entryId, Category.PEOPLE, Set.of("owner"), worldName, allocation.region(), 0);
            worlds.whenPeopleWorldReady(worldName, readyCalls::incrementAndGet);

            assertTrue(worlds.deletePrivateWorld(entry));
            ioThread.runAll();
            serverThread.runAll();

            assertFalse(Files.exists(migratedFolder(worldName)), "the abandoned copy leaves nothing behind");
            assertEquals(0, createWorldCalls.get());
            assertEquals(0, readyCalls.get());
            assertNull(createdWorlds.get(worldName));
        }
    }

    @Test
    void shuttingDownStopsQueuedCopiesFromCreatingWorlds() {
        WorldModule worlds = newModule();
        UUID entryId = UUID.randomUUID();
        try (var bukkit = mockStatic(Bukkit.class)) {
            stubBukkit(bukkit);
            worlds.allocate(Category.PEOPLE, 0, entryId);

            worlds.shutdown();
            ioThread.runAll();
            serverThread.runAll();

            assertEquals(0, createWorldCalls.get(), "no world is created after the plugin shuts down");
            assertFalse(worlds.isPeopleWorldReady(worldNameOf(entryId)));
        }
    }
}
