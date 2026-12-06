package org.thehill.hill175.party;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thehill.hill175.party.PartyStore.Campus;
import org.thehill.hill175.party.PartyStore.Phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class PartyStoreTest {
    private static Campus campus(String owner, String label) {
        return new Campus(owner, label, UUID.randomUUID(), "hill_people_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                Phase.READY, Map.of(), Map.of(), Instant.EPOCH);
    }

    private static Map<String, Campus> registry(Campus... campuses) {
        Map<String, Campus> registry = new LinkedHashMap<>();
        for (Campus campus : campuses) {
            registry.put(campus.ownerKey(), campus);
        }
        return registry;
    }

    @Test
    void savesInTheBackgroundAndFlushPutsEverythingOnDisk(@TempDir Path folder) throws Exception {
        PartyStore store = new PartyStore(folder);
        Campus first = campus("first", "First");

        store.saveAsync(registry(first));
        store.flush();

        assertEquals(first, new PartyStore(folder).load().get("first"));
        store.close();
    }

    @Test
    void aBurstOfSavesEndsWithTheNewestSnapshotOnDisk(@TempDir Path folder) throws Exception {
        PartyStore store = new PartyStore(folder);
        Map<String, Campus> growing = new LinkedHashMap<>();
        Campus last = null;
        for (int index = 0; index < 30; index++) {
            last = campus("owner-" + index, "Owner " + index);
            growing.put(last.ownerKey(), last);
            store.saveAsync(Map.copyOf(growing));
        }

        store.flush();

        Map<String, Campus> stored = new PartyStore(folder).load();
        assertEquals(30, stored.size());
        assertEquals(last, stored.get("owner-29"));
        store.close();
    }

    @Test
    void closeWritesPendingStateAndLaterSavesAreSynchronous(@TempDir Path folder) throws Exception {
        PartyStore store = new PartyStore(folder);
        Campus queued = campus("queued", "Queued");
        store.saveAsync(registry(queued));

        store.close();

        assertEquals(queued, new PartyStore(folder).load().get("queued"), "close is a blocking final flush");
        Campus after = campus("after", "After");
        store.saveAsync(registry(after));
        assertEquals(after, new PartyStore(folder).load().get("after"), "saves after close are written before returning");
    }

    @Test
    void aFailedBackgroundWriteIsReportedAndFlushThrows(@TempDir Path folder) throws Exception {
        Files.createDirectory(folder.resolve("parties.yml"));
        PartyStore store = new PartyStore(folder);
        CompletableFuture<Exception> reported = new CompletableFuture<>();
        store.onWriteFailure(reported::complete);

        store.saveAsync(registry(campus("owner", "Owner")));

        Exception failure = reported.get(10, TimeUnit.SECONDS);
        assertNotEquals(null, failure);
        assertThrows(IOException.class, store::flush);
        assertThrows(IOException.class, store::close);
    }
}
