package org.thehill.hill175.world;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class StampedCacheTest {
    private static final long recheckNanos = 5_000_000_000L;

    private final AtomicLong clock = new AtomicLong();
    private final AtomicInteger loads = new AtomicInteger();

    private StampedCache<Integer> cache() {
        return new StampedCache<>(folder -> loads.incrementAndGet(), clock::get, recheckNanos, "watched.yml");
    }

    @Test
    void loadsOncePerFolderAndServesRepeatedCallsFromMemory(@TempDir Path folder) {
        StampedCache<Integer> cache = cache();

        assertEquals(1, cache.get(folder));
        assertEquals(1, cache.get(folder));
        assertEquals(1, cache.get(folder));
        assertEquals(1, loads.get());
    }

    @Test
    void doesNotLookAtTheDiskAgainWithinTheRecheckInterval(@TempDir Path folder) throws IOException {
        StampedCache<Integer> cache = cache();
        cache.get(folder);
        Path watched = folder.resolve("watched.yml");
        Files.writeString(watched, "changed");

        clock.addAndGet(recheckNanos - 1);

        assertEquals(1, cache.get(folder), "a change is only noticed after the interval");
        assertEquals(1, loads.get());
    }

    @Test
    void reloadsAfterTheIntervalWhenAWatchedFileChanged(@TempDir Path folder) throws IOException {
        StampedCache<Integer> cache = cache();
        cache.get(folder);
        Files.writeString(folder.resolve("watched.yml"), "changed");

        clock.addAndGet(recheckNanos);

        assertEquals(2, cache.get(folder));
        assertEquals(2, cache.get(folder));
        assertEquals(2, loads.get());
    }

    @Test
    void keepsTheValueAfterTheIntervalWhenNothingChanged(@TempDir Path folder) throws IOException {
        Path watched = folder.resolve("watched.yml");
        Files.writeString(watched, "same");
        Files.setLastModifiedTime(watched, FileTime.fromMillis(1_000_000L));
        StampedCache<Integer> cache = cache();
        cache.get(folder);

        clock.addAndGet(recheckNanos * 3);

        assertEquals(1, cache.get(folder));
        assertEquals(1, loads.get(), "an unchanged folder is not reloaded");
    }

    @Test
    void invalidatingForgetsOneFolderOrEveryFolder(@TempDir Path first, @TempDir Path second) {
        StampedCache<Integer> cache = cache();
        cache.get(first);
        cache.get(second);

        cache.invalidate(first);
        assertEquals(3, cache.get(first));
        assertEquals(2, cache.get(second));

        cache.invalidateAll();
        cache.get(first);
        cache.get(second);
        assertEquals(5, loads.get());
    }
}
