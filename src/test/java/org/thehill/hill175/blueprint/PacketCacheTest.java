package org.thehill.hill175.blueprint;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PacketCacheTest {
    private static final List<BlockChange> PACKET = List.of(new BlockChange(new BlockPosition(0, 64, 0),
            TestBlocks.block("minecraft:stone"), TestBlocks.block("minecraft:bricks")));

    @Test
    void aPacketIsLoadedOnceNoMatterHowOftenItIsAskedFor() {
        PacketCache cache = new PacketCache(Runnable::run, 8);
        AtomicInteger loads = new AtomicInteger();

        var first = cache.get(1, () -> { loads.incrementAndGet(); return PACKET; });
        var second = cache.get(1, () -> { loads.incrementAndGet(); return PACKET; });

        assertSame(first, second);
        assertEquals(1, loads.get());
        assertEquals(PACKET, first.join());
        assertNotNull(cache.cached(1));
    }

    @Test
    void theLeastRecentlyUsedFinishedPacketsAreDropped() {
        PacketCache cache = new PacketCache(Runnable::run, 2);
        AtomicInteger loads = new AtomicInteger();
        for (long number = 1; number <= 3; number++) cache.get(number, () -> { loads.incrementAndGet(); return PACKET; });

        assertEquals(2, cache.size());
        assertNull(cache.cached(1));
        cache.get(1, () -> { loads.incrementAndGet(); return PACKET; });
        assertEquals(4, loads.get());
    }

    @Test
    void aFailedLoadIsNotKeptSoTheNextCallTriesAgain() {
        PacketCache cache = new PacketCache(Runnable::run, 8);

        var failed = cache.get(5, () -> { throw new IOException("checksum mismatch"); });
        CompletionException error = assertThrows(CompletionException.class, failed::join);
        assertEquals("checksum mismatch", error.getCause().getMessage());
        assertEquals(0, cache.size());

        assertEquals(PACKET, cache.get(5, () -> PACKET).join());
    }

    @Test
    void anUnfinishedPacketIsNeverReportedAsCached() {
        java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
        PacketCache cache = new PacketCache(queued::add, 8);

        var pending = cache.get(9, () -> PACKET);

        assertNull(cache.cached(9));
        queued.forEach(Runnable::run);
        assertEquals(PACKET, pending.join());
        assertEquals(PACKET, cache.cached(9));
    }
}
