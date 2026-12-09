package org.thehill.hill175.minigames.arena;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.bukkit.Material;

final class ArenaLayout {
    static final int FLOOR = 96;
    static final int RUN_BOTTOM = FLOOR - 12;
    static final int DANCE_EDGE = 10;
    static final int RACE_STAGES = 7;
    static final int RACE_SPACING = 10;
    static final int RACE_LAST = RACE_STAGES - 1;

    private static final List<Material> COLORS = List.of(Material.RED_WOOL, Material.YELLOW_WOOL,
            Material.LIME_WOOL, Material.LIGHT_BLUE_WOOL, Material.PINK_WOOL, Material.ORANGE_WOOL);
    private static final int DANCE_SIZE = DANCE_EDGE * 2 + 1;
    private static final int DANCE_TILE = 3;

    enum Game {
        SPLEEF("spleef", "Spleef", "Dig the snow beneath your opponents."),
        TNT_JUMP("tnt_jump", "TNT Jump", "Use your Blast Charge on each platform. Steer in the air."),
        TNT_RUN("tnt_run", "TNT Run", "Keep moving. The tiles crumble behind you."),
        BLOCK_PARTY("block_party", "Block Party", "Stand on the announced color before the floor drops.");

        final String id;
        final String title;
        final String instructions;

        Game(String id, String title, String instructions) {
            this.id = id;
            this.title = title;
            this.instructions = instructions;
        }

        static Game fromId(String id) {
            for (Game game : values()) {
                if (game.id.equals(id)) return game;
            }
            throw new IllegalArgumentException("Unknown arena game: " + id);
        }

        int originX() {
            return ordinal() * 160;
        }
    }

    record Tile(int x, int y, int z, Material material) {}

    private ArenaLayout() {}

    static List<Tile> course(Game game) {
        List<Tile> tiles = new ArrayList<>();
        switch (game) {
            case SPLEEF -> {
                for (int x = -13; x <= 13; x++) {
                    for (int z = -13; z <= 13; z++) {
                        if (x * x + z * z <= 169) {
                            tiles.add(new Tile(x, FLOOR, z, Material.SNOW_BLOCK));
                        }
                    }
                }
            }
            case TNT_RUN -> {
                for (int y = FLOOR; y >= RUN_BOTTOM; y -= 6) {
                    for (int x = -11; x <= 11; x++) {
                        for (int z = -11; z <= 11; z++) {
                            if (Math.abs(x) + Math.abs(z) > 18) continue;
                            boolean amber = (x + z) % 2 == 0;
                            tiles.add(new Tile(x, y, z, amber ? Material.RED_SANDSTONE : Material.SANDSTONE));
                            tiles.add(new Tile(x, y - 1, z, Material.TNT));
                        }
                    }
                }
            }
            case TNT_JUMP -> {
                for (int stage = 0; stage < RACE_STAGES; stage++) {
                    int centerZ = stage * RACE_SPACING;
                    int centerX = raceCenterX(stage);
                    int halfWidth = raceHalfWidth(stage);
                    for (int x = centerX - halfWidth; x <= centerX + halfWidth; x++) {
                        for (int z = centerZ - 2; z <= centerZ + 2; z++) {
                            Material material = stage == RACE_LAST ? Material.GOLD_BLOCK
                                    : z == centerZ ? Material.REDSTONE_BLOCK : Material.POLISHED_DEEPSLATE;
                            tiles.add(new Tile(x, FLOOR, z, material));
                            if (Math.abs(x - centerX) == halfWidth) {
                                tiles.add(new Tile(x, FLOOR - 1, z, Material.RED_CONCRETE));
                            }
                        }
                    }
                }
            }
            case BLOCK_PARTY -> tiles.addAll(danceFloor(new Random(0)));
        }
        return List.copyOf(tiles);
    }

    static List<Tile> danceFloor(Random random) {
        List<Tile> tiles = new ArrayList<>(DANCE_SIZE * DANCE_SIZE);
        List<Material> swatches = new ArrayList<>(COLORS);
        Set<Material> used = EnumSet.noneOf(Material.class);
        for (int x = -DANCE_EDGE; x <= DANCE_EDGE; x += DANCE_TILE) {
            for (int z = -DANCE_EDGE; z <= DANCE_EDGE; z += DANCE_TILE) {
                Material color = used.size() < COLORS.size()
                        ? swatches.remove(random.nextInt(swatches.size()))
                        : COLORS.get(random.nextInt(COLORS.size()));
                used.add(color);
                for (int dx = 0; dx < DANCE_TILE; dx++) {
                    for (int dz = 0; dz < DANCE_TILE; dz++) {
                        tiles.add(new Tile(x + dx, FLOOR, z + dz, color));
                    }
                }
            }
        }
        return List.copyOf(tiles);
    }

    static Material target(List<Tile> floor, Random random) {
        return floor.get(random.nextInt(floor.size())).material();
    }

    static int danceWindowTicks(int round) {
        return Math.max(45, 120 - round * 9);
    }

    static int raceStage(double x, double z) {
        int blockZ = (int) Math.floor(z);
        int stage = Math.floorDiv(blockZ + 2, RACE_SPACING);
        if (stage < 0 || stage >= RACE_STAGES || Math.abs(blockZ - stage * RACE_SPACING) > 2) return -1;
        if (Math.abs((int) Math.floor(x) - raceCenterX(stage)) > raceHalfWidth(stage)) return -1;
        return stage;
    }

    static int raceCenterX(int stage) {
        return switch (stage) {
            case 2, 5 -> -4;
            case 3 -> 4;
            default -> 0;
        };
    }

    private static int raceHalfWidth(int stage) {
        return stage == 0 || stage == RACE_LAST ? 7 : 5;
    }
}
