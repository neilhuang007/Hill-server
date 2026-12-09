package org.thehill.hill175.minigames.plugins;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.persistence.PersistentDataType;

final class ArenaScenery {
    private record Palette(Material foundation, Material seats, Material trim, Material stripe, Material flag) {}

    private ArenaScenery() {}

    static void install(World world, String game, int center) {
        var installed = new NamespacedKey("hill175", "grandstand_v1_" + game);
        var state = world.getPersistentDataContainer();
        if (state.has(installed, PersistentDataType.BYTE)) return;
        Palette palette = switch (game) {
            case "spleef" -> new Palette(Material.PACKED_ICE, Material.QUARTZ_STAIRS,
                    Material.BLUE_ICE, Material.SMOOTH_QUARTZ, Material.LIGHT_BLUE_BANNER);
            case "tnt_jump" -> new Palette(Material.POLISHED_DEEPSLATE, Material.CUT_COPPER_STAIRS,
                    Material.YELLOW_CONCRETE, Material.BLACK_CONCRETE, Material.YELLOW_BANNER);
            case "tnt_run" -> new Palette(Material.RED_NETHER_BRICKS, Material.POLISHED_BLACKSTONE_BRICK_STAIRS,
                    Material.RED_TERRACOTTA, Material.CHISELED_RED_SANDSTONE, Material.ORANGE_BANNER);
            case "block_party" -> new Palette(Material.PURPLE_CONCRETE, Material.PURPUR_STAIRS,
                    Material.CYAN_CONCRETE, Material.MAGENTA_CONCRETE, Material.MAGENTA_BANNER);
            default -> throw new IllegalArgumentException("No stands for " + game);
        };
        for (BlockFace outward : new BlockFace[]{BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST}) {
            // Split the seating into two banks with a central viewing arch and a clear sightline.
            for (int side : new int[]{-1, 1}) {
                for (int i = 5; i <= 15; i++) {
                    int along = side * i;
                    for (int tier = 0; tier < 3; tier++) {
                        int distance = 28 + tier;
                        int y = 96 + tier;
                        put(world, center, outward, along, distance, y - 1, palette.foundation);
                        var seat = (Stairs) palette.seats.createBlockData();
                        seat.setFacing(outward);
                        int x = center + distance * outward.getModX() + along * outward.getModZ();
                        int z = distance * outward.getModZ() - along * outward.getModX();
                        world.getBlockAt(x, y, z).setBlockData(seat, false);
                    }
                    int roofY = 96 + 9;
                    for (int distance = 28; distance <= 31; distance++) {
                        put(world, center, outward, along, distance, roofY,
                                i % 4 < 2 ? palette.trim : palette.stripe);
                    }
                    if (i == 5 || i == 15) {
                        for (int y = 96 - 1; y < roofY; y++) {
                            put(world, center, outward, along, 31, y, palette.foundation);
                        }
                        put(world, center, outward, along, 29, roofY - 1, Material.SEA_LANTERN);
                    }
                }
            }
            for (int along = -4; along <= 4; along++) {
                int height = Math.abs(along) == 4 ? 5 : Math.abs(along) == 3 ? 6 : 7;
                if (Math.abs(along) == 4) {
                    for (int y = 96 - 1; y < 96 + height; y++) {
                        put(world, center, outward, along, 28, y, palette.foundation);
                    }
                }
                put(world, center, outward, along, 28, 96 + height,
                        along == 0 ? Material.SEA_LANTERN : palette.trim);
            }
            put(world, center, outward, 0, 28, 96 + 8, palette.flag);
        }
        state.set(installed, PersistentDataType.BYTE, (byte) 1);
    }

    private static void put(World world, int center, BlockFace outward, int along, int distance, int y, Material material) {
        int x = center + distance * outward.getModX() + along * outward.getModZ();
        int z = distance * outward.getModZ() - along * outward.getModX();
        world.getBlockAt(x, y, z).setType(material, false);
    }
}
