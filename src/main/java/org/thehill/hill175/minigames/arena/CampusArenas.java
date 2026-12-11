package org.thehill.hill175.minigames.arena;

import static org.bukkit.Material.*;
import static org.thehill.hill175.blueprint.CampusGameCopy.*;

import java.util.List;
import net.kyori.adventure.text.Component;
import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Directional;
import org.bukkit.block.sign.Side;
import org.bukkit.persistence.PersistentDataType;
import org.thehill.hill175.blueprint.CampusGameCopy;

public final class CampusArenas {
    private static final NamespacedKey INSTALLED = new NamespacedKey("hill175", "campus_outdoor_arenas_v1");
    private static final List<Court> COURTS = List.of(
            new Court(TNT_RUN, "AtheyQuad", "Athey", "Quad", 89, 82, 30, -1),
            new Court(TNT_RUN, "WendellQuad", "Wendell", "Quad", 440, 86, 61, 1),
            new Court(TNT_JUMP, "AtheySteps", "Athey", "Steps", 85, 82, 26, -1),
            new Court(TNT_JUMP, "WendellSteps", "Wendell", "Steps", 437, 86, 68, 1),
            new Court(SPLEEF, "WendellSnow", "Wendell", "Snow", 435, 86, 77, 1),
            new Court(BLOCK_PARTY, "AtheyWinterBall", "Athey", "Winter Ball", 96, 82, 35, -1));
    private static final int[] TNT_RADII_SQUARED = {455, 360, 650, 493};

    private record Court(CampusGameCopy copy, String id, String landmark, String title, int x, int y, int z,
                         int gallerySide) {
        int radius() {
            return copy == BLOCK_PARTY ? 13 : 22;
        }

        int pitBase() {
            return y - switch (copy) {
                case TNT_RUN, TNT_JUMP -> 33;
                case SPLEEF -> 23;
                case BLOCK_PARTY -> 10;
                default -> throw new IllegalStateException(copy.name());
            };
        }

        int wallTop() {
            return y + (copy == BLOCK_PARTY ? 10 : 32);
        }

        boolean containsPlayArea(Block block) {
            int r = radius();
            return block.getX() >= x - r && block.getX() <= x + r
                    && block.getZ() >= z - r && block.getZ() <= z + r
                    && block.getY() > pitBase() && block.getY() <= wallTop();
        }

        int galleryX() {
            return x + (gallerySide > 0 ? 10 : 0);
        }

        int galleryZ() {
            return z + gallerySide * (radius() + 4);
        }

        int galleryY() {
            return y + 5;
        }

        Location gallerySpawn(World world) {
            return new Location(world, galleryX() + 0.5, galleryY() + 1, galleryZ() + 0.5,
                    gallerySide < 0 ? 0f : 150f, 10f);
        }
    }

    private final World world;

    private CampusArenas(World world) {
        this.world = world;
    }

    public static String worldForArena(String arenaName) {
        for (Court court : COURTS) {
            if (court.id().equalsIgnoreCase(arenaName)) return court.copy().worldName();
        }
        return null;
    }

    public static boolean isCampusScenery(Block block) {
        String worldName = block.getWorld().getName();
        boolean campusArenaWorld = false;
        for (Court court : COURTS) {
            if (!court.copy().worldName().equals(worldName)) continue;
            campusArenaWorld = true;
            if (court.containsPlayArea(block)) return false;
        }
        return campusArenaWorld;
    }

    public static void install(World world) {
        var courts = COURTS.stream().filter(court -> court.copy().worldName().equals(world.getName())).toList();
        if (courts.isEmpty()) return;
        var state = world.getPersistentDataContainer();
        if (state.has(INSTALLED, PersistentDataType.BYTE)) return;
        var arena = new CampusArenas(world);
        for (Court court : courts) arena.build(court);
        world.setSpawnLocation(courts.getFirst().gallerySpawn(world));
        state.set(INSTALLED, PersistentDataType.BYTE, (byte) 1);
    }

    private void build(Court court) {
        int x = court.x(), y = court.y(), z = court.z(), r = court.radius(), base = court.pitBase();
        box(x - r, base, z - r, x + r, base, z + r, POLISHED_ANDESITE);
        box(x - r, base + 1, z - r, x + r, y + 1, z + r, AIR);
        ring(x, z, r + 1, base, y, STONE_BRICKS);
        ring(x, z, r + 1, y + 1, court.wallTop(), BARRIER);
        switch (court.copy()) {
            case TNT_RUN, TNT_JUMP -> tntFloors(court);
            case SPLEEF -> {
                for (int layer = 0; layer < 3; layer++) {
                    int floorY = y - 8 * layer;
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            if (dx * dx + dz * dz <= 461) put(x + dx, floorY, z + dz, SNOW_BLOCK);
                        }
                    }
                }
            }
            case BLOCK_PARTY -> box(x - r, y, z - r, x + r, y, z + r, BLACK_CONCRETE);
            default -> throw new IllegalStateException(court.copy().name());
        }
        gallery(court);
    }

    private void tntFloors(Court court) {
        for (int layer = 0; layer < TNT_RADII_SQUARED.length; layer++) {
            int floorY = court.y() - layer * 8;
            int radiusSquared = TNT_RADII_SQUARED[layer];
            int bound = layer == 2 ? 19 : court.radius();
            for (int dx = -bound; dx <= bound; dx++) {
                for (int dz = -bound; dz <= bound; dz++) {
                    int distanceSquared = dx * dx + dz * dz;
                    if (distanceSquared > radiusSquared) continue;
                    put(court.x() + dx, floorY - 1, court.z() + dz, TNT);
                    Material surface = distanceSquared > radiusSquared - 85 ? GRAVEL
                            : tntAccent(court, dx, dz) ? RED_SAND : SAND;
                    put(court.x() + dx, floorY, court.z() + dz, surface);
                }
            }
        }
    }

    private static boolean tntAccent(Court court, int x, int z) {
        if (court.copy() == TNT_RUN) {
            return court.gallerySide() < 0 ? Math.abs(x) <= 2 || Math.abs(z) <= 2 : Math.floorMod(z, 7) <= 1;
        }
        return court.gallerySide() < 0 ? Math.abs(x) <= 2 || (Math.abs(z + 3) <= 2 && Math.abs(x) <= 9)
                : Math.floorMod(x + z, 12) <= 2;
    }

    private void gallery(Court court) {
        int x = court.galleryX(), y = court.galleryY(), z = court.galleryZ(), side = court.gallerySide();
        for (int dx : new int[]{-3, 3}) {
            for (int dz : new int[]{-1, 1}) {
                box(x + dx, court.y() + 1, z + dz, x + dx, y - 1, z + dz, STONE_BRICKS);
                put(x + dx, y, z + dz, SEA_LANTERN);
            }
        }
        Material planks = court.copy() == BLOCK_PARTY ? DARK_OAK_PLANKS : SPRUCE_PLANKS;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.abs(dx) != 3 || Math.abs(dz) != 1) put(x + dx, y, z + dz, planks);
                if (Math.abs(dx) == 4 || Math.abs(dz) == 2) {
                    put(x + dx, y + 1, z + dz, LIGHT_BLUE_STAINED_GLASS);
                    put(x + dx, y + 2, z + dz, GLASS);
                }
            }
        }
        put(x, y + 2, z + side * 2, planks);
        var block = world.getBlockAt(x, y + 2, z + side);
        var data = (Directional) SPRUCE_WALL_SIGN.createBlockData();
        data.setFacing(side < 0 ? BlockFace.SOUTH : BlockFace.NORTH);
        block.setBlockData(data, false);
        var sign = (Sign) block.getState();
        var text = sign.getSide(Side.FRONT);
        text.line(0, Component.text(court.landmark()));
        text.line(1, Component.text(court.title()));
        text.line(2, Component.text("Spectators"));
        text.setColor(DyeColor.WHITE);
        text.setGlowingText(true);
        sign.setWaxed(true);
        sign.update(true, false);
    }

    private void ring(int x, int z, int radius, int bottom, int top, Material material) {
        for (int side : new int[]{-radius, radius}) {
            box(x + side, bottom, z - radius, x + side, top, z + radius, material);
            box(x - radius + 1, bottom, z + side, x + radius - 1, top, z + side, material);
        }
    }

    private void box(int x1, int y1, int z1, int x2, int y2, int z2, Material material) {
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                for (int y = y1; y <= y2; y++) put(x, y, z, material);
            }
        }
    }

    private void put(int x, int y, int z, Material material) {
        var block = world.getBlockAt(x, y, z);
        if (block.getType() != material) block.setType(material, false);
    }
}
