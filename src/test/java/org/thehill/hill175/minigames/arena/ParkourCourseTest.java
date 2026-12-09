package org.thehill.hill175.minigames.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

class ParkourCourseTest {
    @Test
    void bundledRouteContainsTheOriginalJumpsAndPlayableLandings() throws Exception {
        byte[] archive;
        try (var stream = ParkourCourse.class.getResourceAsStream(ParkourCourse.RESOURCE)) {
            assertNotNull(stream);
            archive = stream.readAllBytes();
        }
        assertEquals("104b6ad13372af014d716bc731e83efad10c8349fc8044397eaa3d245122a6bf",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive)));

        Map<String, String> blocks = new HashMap<>();
        try (var reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ByteArrayInputStream(archive)), StandardCharsets.US_ASCII))) {
            for (String line; (line = reader.readLine()) != null; ) {
                String[] row = line.split("\t", 4);
                assertFalse(row[3].contains("command_block"));
                assertNull(blocks.put(String.join("/", row[0], row[1], row[2]), row[3]));
            }
        }

        ParkourCourse course = new ParkourCourse(null, 0, 0, 0);
        assertEquals("minecraft:oak_planks", blocks.get(blockBelow(course.start())));
        assertEquals("minecraft:cyan_wool", blocks.get("-2/-1/5"));
        assertNull(blocks.get("-2/-1/4"));
        assertEquals("minecraft:cyan_wool", blocks.get("-2/-1/3"));
        assertEquals("minecraft:slime_block", blocks.get("-2/-5/-51"));
        assertEquals("minecraft:iron_chain[waterlogged=false,axis=x]", blocks.get("-2/-1/-140"));

        for (int checkpoint = 1; checkpoint <= course.checkpointCount(); checkpoint++) {
            Location spawn = course.respawn(checkpoint);
            assertEquals("minecraft:emerald_block", blocks.get(blockBelow(spawn)));
            assertNull(blocks.get(key(spawn, 0)));
            assertNull(blocks.get(key(spawn, 1)));
            assertEquals(checkpoint, course.checkpointAt(spawn));
        }
        assertEquals("minecraft:gold_block", blocks.get("-2/-1/-172"));
        assertNull(blocks.get("-2/-2/-172"));
    }

    @Test
    void courseOffsetsKeepTheFinishAndRecoveryInsideTheArena() {
        ParkourCourse course = new ParkourCourse(null, 640, 96, 10);
        assertEquals(new Location(null, 638.5, 96, 18.5, 180, 0), course.start());
        assertEquals(course.start(), course.respawn(0));
        assertEquals(0, course.checkpointAt(course.start()));
        assertEquals(1, course.checkpointAt(new Location(null, 636.5, 96, -17.5)));
        assertEquals(0, course.checkpointAt(new Location(null, 636.5, 97, -17.5)));
        assertTrue(course.finishAt(new Location(null, 638.5, 96, -161.5)));
        assertFalse(course.finishAt(new Location(null, 639.5, 96, -161.5)));
        assertTrue(course.fell(new Location(null, 638.5, 91.8, -41.5)));
        assertFalse(course.fell(new Location(null, 638.5, 92, -41.5)));
        assertTrue(course.fell(new Location(null, 632.5, 96, -41.5)));
    }

    private static String blockBelow(Location location) {
        return key(location, -1);
    }

    private static String key(Location location, int dy) {
        return location.getBlockX() + "/" + (location.getBlockY() + dy) + "/" + location.getBlockZ();
    }
}
