package org.thehill.hill175.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurvivalInventoryStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void savesOneAtomicYamlFilePerUuid() throws Exception {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000000175");
        SurvivalInventoryStore store = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());
        SurvivalPlayerState state = new SurvivalPlayerState(
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                3,
                0.25f,
                42,
                18,
                6.0f,
                0.0f,
                19.0,
                300,
                0,
                new SurvivalLocationSnapshot("hill_survival", 0.5, 80.0, 0.5, 0.0f, 0.0f),
                null
        );

        store.save(playerId, state);
        assertTrue(store.flush());

        Path expectedFile = tempDir.resolve("survival-inventories").resolve(playerId + ".yml");
        assertTrue(Files.isRegularFile(expectedFile));
        try (Stream<Path> files = Files.list(expectedFile.getParent())) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
        SurvivalPlayerState loaded = store.load(playerId).orElseThrow();
        assertEquals(SurvivalPlayerState.STORAGE_SIZE, loaded.storage().size());
        assertEquals(3, loaded.level());
        assertEquals("hill_survival", loaded.location().orElseThrow().worldName());
    }

    @Test
    void corruptYamlFallsBackToMissingState() throws Exception {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001851");
        Path directory = tempDir.resolve("survival-inventories");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(playerId + ".yml"), "inventory: [unterminated");

        SurvivalInventoryStore store = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());

        assertTrue(store.load(playerId).isEmpty());
    }

    @Test
    void resumeIntentPersistsAcrossStoreInstances() throws Exception {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001752");
        SurvivalInventoryStore store = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());

        store.markActive(playerId);
        assertTrue(store.flush());

        Path expectedFile = tempDir.resolve("survival-resume-intent").resolve(playerId + ".yml");
        assertTrue(Files.isRegularFile(expectedFile));
        assertTrue(store.isActive(playerId));
        assertTrue(new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger()).isActive(playerId));
        try (Stream<Path> files = Files.list(expectedFile.getParent())) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void markInactiveClearsOnlyResumeIntent() {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001753");
        SurvivalInventoryStore store = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());

        store.save(playerId, sampleState());
        store.markActive(playerId);
        assertTrue(store.flush());
        store.markInactive(playerId);

        assertFalse(store.isActive(playerId));
        assertTrue(store.load(playerId).isPresent());
    }

    @Test
    void deathPendingMarkerPersistsUntilCleared() {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001754");
        SurvivalInventoryStore store = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());

        store.markDeathPending(playerId);
        assertTrue(store.flush());

        assertTrue(store.isDeathPending(playerId));
        assertTrue(new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger()).isDeathPending(playerId));
        store.clearDeathPending(playerId);
        assertFalse(store.isDeathPending(playerId));
    }

    @Test
    void changesAreReadFromMemoryAtOnceAndWrittenInTheBackgroundCoalesced() {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001755");
        SurvivalInventoryStore store = slowStore();

        store.save(playerId, sampleState());
        store.save(playerId, sampleState());
        store.markActive(playerId);
        store.markInactive(playerId);
        store.markDeathPending(playerId);

        assertTrue(store.load(playerId).isPresent());
        assertFalse(store.isActive(playerId));
        assertTrue(store.isDeathPending(playerId));
        assertFalse(Files.exists(tempDir.resolve("inv").resolve(playerId + ".yml")), "no disk write on the calling thread");
        assertTrue(store.flush());
        assertTrue(Files.isRegularFile(tempDir.resolve("inv").resolve(playerId + ".yml")));
        assertTrue(Files.isRegularFile(tempDir.resolve("death").resolve(playerId + ".yml")));
        assertFalse(Files.exists(tempDir.resolve("resume").resolve(playerId + ".yml")), "active then inactive collapses to the final delete");
        assertEquals(3, store.completedWrites(), "one write per file, not per call");
    }

    @Test
    void firstLoadReadsTheDiskOnceThenServesTheCache() throws Exception {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001756");
        SurvivalInventoryStore writer = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());
        writer.save(playerId, sampleState());
        writer.markActive(playerId);
        assertTrue(writer.flush());

        SurvivalInventoryStore reader = new SurvivalInventoryStore(tempDir.toFile(), Logger.getAnonymousLogger());
        assertTrue(reader.load(playerId).isPresent());
        assertTrue(reader.isActive(playerId));
        Files.delete(tempDir.resolve("survival-inventories").resolve(playerId + ".yml"));
        Files.delete(tempDir.resolve("survival-resume-intent").resolve(playerId + ".yml"));

        assertTrue(reader.load(playerId).isPresent(), "served from memory after the first load");
        assertTrue(reader.isActive(playerId));
    }

    @Test
    void closeAllFlushesEveryLiveStore() {
        UUID playerId = UUID.fromString("00000000-0000-0000-0000-000000001757");
        SurvivalInventoryStore store = slowStore();
        store.markActive(playerId);
        assertFalse(Files.exists(tempDir.resolve("resume").resolve(playerId + ".yml")));

        SurvivalInventoryStore.closeAll();

        assertTrue(Files.isRegularFile(tempDir.resolve("resume").resolve(playerId + ".yml")));
    }

    private SurvivalInventoryStore slowStore() {
        return new SurvivalInventoryStore(tempDir.resolve("inv"), tempDir.resolve("resume"), tempDir.resolve("death"),
                Logger.getAnonymousLogger(), 60_000L, 50L, 5_000L);
    }

    private static SurvivalPlayerState sampleState() {
        return new SurvivalPlayerState(
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                1,
                0.5f,
                7,
                20,
                5.0f,
                0.0f,
                20.0,
                300,
                0,
                new SurvivalLocationSnapshot("hill_survival", 12.5, 71.0, -4.5, 90.0f, 15.0f),
                null
        );
    }
}
