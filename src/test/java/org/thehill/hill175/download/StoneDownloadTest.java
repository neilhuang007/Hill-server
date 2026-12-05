package org.thehill.hill175.download;

import net.kyori.adventure.nbt.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class StoneDownloadTest {
    @TempDir Path temp;

    @Test void repeatRequestsHaveDistinctPersistentPatterns() throws Exception {
        var ledger = new StoneLedger(temp);
        UUID player = UUID.randomUUID();
        int first = ledger.reserve(player, "a".repeat(32));
        int second = new StoneLedger(temp).reserve(player, "b".repeat(32));
        assertNotEquals(first, second);
        var patterns = new HashSet<String>();
        var site = StoneSites.ALL.getFirst();
        for (int i = 0; i < 1024; i++) {
            String pattern = site.pattern(i);
            assertTrue(patterns.add(pattern));
            assertEquals(pattern.charAt(5) - '0', pattern.substring(0, 5).chars().map(c -> c - '0').sum() % 4);
        }
        assertNotEquals(site.pattern(first), site.pattern(second));
        var ids = new HashSet<List<String>>();
        for (int i : new int[]{0, 1, 1024, 1024 * 1024, 1024 * 1024 + 1024}) {
            assertTrue(ids.add(StoneSites.ALL.subList(0, 3).stream().map(s -> s.pattern(i)).toList()));
        }
    }

    // Add three surveyed chunks to a synthetic region containing the old binary fingerprint fixture in slot zero.
    static byte[] withStoneSites(byte[] region) throws Exception {
        var rows = StoneSites.REGIONS.get("r.0.0.mca");
        var output = new ByteArrayOutputStream();
        output.write(region);
        BitSet classes = new BitSet(3);
        Map<Integer, Integer> locations = new HashMap<>();
        for (var item : new TreeMap<>(rows).entrySet()) {
            var s = item.getValue().getFirst();
            if (item.getKey() == 0 || s.face() != 'U' || s.base().endsWith("_slab") || classes.get(s.id() % 3)) continue;
            var palette = ListBinaryTag.builder(BinaryTagTypes.COMPOUND);
            palette.add(CompoundBinaryTag.empty().putString("Name", "minecraft:air"));
            palette.add(CompoundBinaryTag.empty().putString("Name", "minecraft:" + s.base()));
            // Adding the accent crosses the four to five bit boundary.
            for (int n = 2; n < 16; n++) palette.add(CompoundBinaryTag.empty().putString("Name", "unused:" + n));
            long[] words = new long[256];
            for (int slot = 0; slot < 24; slot++) {
                var p = s.point(slot);
                int index = 256 * p.y() + 16 * p.z() + p.x();
                words[index / 16] |= 1L << ((index % 16) * 4);
            }
            var states = CompoundBinaryTag.empty().put("palette", palette.build()).putLongArray("data", words);
            var section = CompoundBinaryTag.empty().putByte("Y", (byte)s.sy()).put("block_states", states);
            var root = CompoundBinaryTag.empty().putInt("xPos", s.cx()).putInt("zPos", s.cz())
                    .put("sections", ListBinaryTag.builder(BinaryTagTypes.COMPOUND).add(section).build());
            var bytes = new ByteArrayOutputStream();
            try (var z = new DeflaterOutputStream(bytes)) { BinaryTagIO.writer().write(root, z); }
            locations.put(item.getKey(), (output.size() / 4096 << 8) | 1);
            var sector = ByteBuffer.allocate(4096);
            sector.putInt(bytes.size()+1).put((byte)2).put(bytes.toByteArray());
            output.write(sector.array());
            classes.set(s.id() % 3);
            if (classes.cardinality() == 3) break;
        }
        assertEquals(3, classes.cardinality());
        byte[] result = output.toByteArray();
        locations.forEach((slot, value) -> ByteBuffer.wrap(result).putInt(slot * 4, value));
        return result;
    }
}
