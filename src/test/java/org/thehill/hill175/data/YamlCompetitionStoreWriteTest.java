package org.thehill.hill175.data;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thehill.hill175.model.Account;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YamlCompetitionStoreWriteTest {
    private static final long LONG_WINDOW_MILLIS = 60_000L;
    @TempDir Path directory;

    private YamlCompetitionStore openWithLongWindow() {
        return new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger(), LONG_WINDOW_MILLIS, 50, 5_000);
    }

    private Path dataFile() {
        return directory.resolve("competition-data.yml");
    }

    private static Account account(String name) {
        return new Account(name, name, "stub:" + name, name, "salt", "hash-" + name, 310_000, Instant.EPOCH);
    }

    private static Entry entry(String owner) {
        return new Entry(UUID.randomUUID(), Category.PLACE, Set.of(owner), "plot",
                new BuildRegion("plot", 0, 0, 0, 20, 30, 20), 0);
    }

    @Test
    void mutationsAreReadableAtOnceButNothingIsWrittenOnTheCallingThread() {
        YamlCompetitionStore store = openWithLongWindow();

        store.saveAccount(account("alice"));
        store.recordConnection("alice", "10.0.0.1", "JOIN");

        assertTrue(store.account("alice").isPresent(), "in memory state is authoritative and immediate");
        assertFalse(Files.exists(dataFile()), "the disk write is left to the background writer");
        assertTrue(store.flushNow());
        assertTrue(Files.exists(dataFile()));
        assertTrue(new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger()).account("alice").isPresent());
    }

    @Test
    void aBurstOfMutationsCoalescesIntoOneWriteOfTheNewestState() {
        YamlCompetitionStore store = openWithLongWindow();
        Entry kept = entry("kept");

        for (int index = 0; index < 150; index++) {
            store.recordConnection("student" + index, "10.0.0." + index, "JOIN");
            store.saveAccount(account("student" + index));
        }
        store.saveEntry(kept);
        store.saveEntry(entry("removed"));
        kept.title("Final title");
        store.deleteEntry(store.entries().stream().filter(entry -> entry.isMember("removed")).findFirst().orElseThrow().id());

        assertTrue(store.flushNow());

        assertEquals(1, store.completedWrites(), "all of the changes were written in a single file write");
        YamlConfiguration written = YamlConfiguration.loadConfiguration(dataFile().toFile());
        assertEquals(150, written.getMapList("connection-audit").size());
        assertEquals(150, written.getConfigurationSection("accounts").getKeys(false).size());
        assertEquals(1, written.getConfigurationSection("entries").getKeys(false).size());
        assertEquals("Final title", written.getString("entries." + kept.id() + ".title"));
    }

    @Test
    void flushNowIsDurableAndAfterCloseEveryFlushWritesSynchronously() {
        YamlCompetitionStore store = openWithLongWindow();
        store.saveAccount(account("before-close"));

        store.close();

        assertTrue(new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger()).account("before-close").isPresent());
        store.saveAccount(account("after-close"));
        assertTrue(new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger()).account("after-close").isPresent(),
                "a late change during shutdown is not lost");
    }

    @Test
    void writeFailuresAreReportedWithoutThrowingAndTheNextFlushRetries() throws Exception {
        YamlCompetitionStore store = new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger(), 0, 50, 5_000);
        File target = dataFile().toFile();
        Files.createDirectories(target.toPath().resolve("blocker"));

        store.saveAccount(account("survivor"));
        assertFalse(store.flushNow(), "a write that cannot complete is reported to the caller instead of throwing");
        assertTrue(store.account("survivor").isPresent());

        Files.delete(target.toPath().resolve("blocker"));
        Files.delete(target.toPath());
        assertTrue(store.flushNow());
        assertTrue(new YamlCompetitionStore(directory.toFile(), Logger.getAnonymousLogger()).account("survivor").isPresent());
    }

    @Test
    void theLeftoverTemporaryFileIsNeverTheLiveFile() throws Exception {
        YamlCompetitionStore store = openWithLongWindow();
        store.saveAccount(account("atomic"));
        assertTrue(store.flushNow());

        assertFalse(Files.exists(directory.resolve("competition-data.yml.tmp")), "the temp file was moved into place");
        assertTrue(Files.readString(dataFile()).contains("atomic"));
    }
}
