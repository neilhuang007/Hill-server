package org.thehill.hill175.minigames.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.minigames.arena.ArenaLayout.Game;
import org.thehill.hill175.minigames.arena.ArenaLayout.Tile;

class ArenaLayoutTest {
    @Test
    void selectsEveryPublicGameAndRejectsUnknownIds() {
        assertEquals(Game.SPLEEF, Game.fromId("spleef"));
        assertEquals(Game.TNT_JUMP, Game.fromId("tnt_jump"));
        assertEquals(Game.TNT_RUN, Game.fromId("tnt_run"));
        assertEquals(Game.BLOCK_PARTY, Game.fromId("block_party"));
        assertThrows(IllegalArgumentException.class, () -> Game.fromId("parkour"));
    }

    @Test
    void spleefHasADiggableDiscWithOpenAirBeneathIt() {
        var floor = ArenaLayout.course(Game.SPLEEF);
        assertTrue(floor.contains(new Tile(0, ArenaLayout.FLOOR, 0, Material.SNOW_BLOCK)));
        assertTrue(floor.contains(new Tile(13, ArenaLayout.FLOOR, 0, Material.SNOW_BLOCK)));
        assertFalse(floor.contains(new Tile(13, ArenaLayout.FLOOR, 13, Material.SNOW_BLOCK)));
        assertTrue(floor.stream().allMatch(tile -> tile.y() == ArenaLayout.FLOOR
                && tile.material() == Material.SNOW_BLOCK));
    }

    @Test
    void everyTntRunTileHasOneTntBlockAndThereAreThreeFloors() {
        var course = ArenaLayout.course(Game.TNT_RUN);
        assertEquals(3, course.stream().filter(tile -> tile.material() != Material.TNT).map(Tile::y).distinct().count());
        Set<Tile> blocks = Set.copyOf(course);
        for (Tile tile : course) {
            if (tile.material() == Material.TNT) continue;
            assertTrue(blocks.contains(new Tile(tile.x(), tile.y() - 1, tile.z(), Material.TNT)));
        }
        assertEquals(ArenaLayout.RUN_BOTTOM - 1, course.stream().mapToInt(Tile::y).min().orElseThrow());
    }

    @Test
    void raceReportsOnlyActualPlatformsAsCheckpoints() {
        var course = ArenaLayout.course(Game.TNT_JUMP);
        Map<Integer, Long> stageSizes = course.stream().filter(tile -> tile.y() == ArenaLayout.FLOOR)
                .collect(Collectors.groupingBy(tile -> ArenaLayout.raceStage(tile.x() + 0.5, tile.z() + 0.5),
                        Collectors.counting()));
        assertEquals(ArenaLayout.RACE_STAGES, stageSizes.size());
        for (int stage = 0; stage <= ArenaLayout.RACE_LAST; stage++) {
            assertEquals(stage == 0 || stage == ArenaLayout.RACE_LAST ? 75L : 55L, stageSizes.get(stage));
            assertEquals(-1, ArenaLayout.raceStage(0, stage * ArenaLayout.RACE_SPACING + 4));
        }
        assertEquals(-1, ArenaLayout.raceStage(-7.01, 0));
        assertEquals(-1, ArenaLayout.raceStage(8, 0));
        assertEquals(-1, ArenaLayout.raceStage(0, -2.01));
        assertEquals(2, ArenaLayout.raceStage(-4, 20));
        assertEquals(-1, ArenaLayout.raceStage(4, 20));
        assertEquals(3, ArenaLayout.raceStage(4, 30));
        assertTrue(course.stream().anyMatch(tile -> tile.material() == Material.GOLD_BLOCK
                && ArenaLayout.raceStage(tile.x(), tile.z()) == ArenaLayout.RACE_LAST));
    }

    @Test
    void everyDanceFloorIsCompleteAndTheTargetAlwaysExists() {
        for (int seed = 0; seed < 100; seed++) {
            Random random = new Random(seed);
            var floor = ArenaLayout.danceFloor(random);
            assertEquals(441, floor.size());
            assertEquals(441, floor.stream().map(tile -> tile.x() + "," + tile.z()).distinct().count());
            assertEquals(6, floor.stream().map(Tile::material).distinct().count());
            Material target = ArenaLayout.target(floor, random);
            assertTrue(floor.stream().anyMatch(tile -> tile.material() == target));
        }
        assertEquals(120, ArenaLayout.danceWindowTicks(0));
        assertTrue(ArenaLayout.danceWindowTicks(2) < ArenaLayout.danceWindowTicks(1));
        assertEquals(45, ArenaLayout.danceWindowTicks(50));
    }
}
