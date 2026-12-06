package org.thehill.hill175.ui;

import org.bukkit.Material;

import java.util.EnumMap;
import java.util.Map;

/** Vanilla Bedrock resource pack texture paths for the materials Hill menus use. Other materials get no image. */
public final class BedrockIcons {
    private static final Map<Material, String> paths = new EnumMap<>(Material.class);

    static {
        paths.put(Material.ARROW, "textures/items/arrow");
        paths.put(Material.BARRIER, "textures/blocks/barrier");
        paths.put(Material.BRICKS, "textures/blocks/brick");
        paths.put(Material.CLOCK, "textures/items/clock_item");
        paths.put(Material.COMPARATOR, "textures/items/comparator");
        paths.put(Material.COMPASS, "textures/items/compass_item");
        paths.put(Material.ENDER_EYE, "textures/items/ender_eye");
        paths.put(Material.ENDER_PEARL, "textures/items/ender_pearl");
        paths.put(Material.FILLED_MAP, "textures/items/map_filled");
        paths.put(Material.MAP, "textures/items/map_empty");
        paths.put(Material.GRASS_BLOCK, "textures/blocks/grass_side_carried");
        paths.put(Material.GRAY_DYE, "textures/items/dye_powder_gray");
        paths.put(Material.LIGHT_GRAY_DYE, "textures/items/dye_powder_silver");
        paths.put(Material.LIME_DYE, "textures/items/dye_powder_lime");
        paths.put(Material.RED_DYE, "textures/items/dye_powder_red");
        paths.put(Material.LAVA_BUCKET, "textures/items/bucket_lava");
        paths.put(Material.LIME_CONCRETE, "textures/blocks/concrete_lime");
        paths.put(Material.RED_CONCRETE, "textures/blocks/concrete_red");
        paths.put(Material.NETHER_STAR, "textures/items/nether_star");
        paths.put(Material.OAK_DOOR, "textures/items/door_wood");
        paths.put(Material.PAINTING, "textures/items/painting");
        paths.put(Material.PAPER, "textures/items/paper");
        paths.put(Material.TRIPWIRE_HOOK, "textures/blocks/trip_wire_source");
        paths.put(Material.WRITABLE_BOOK, "textures/items/book_writable");
        paths.put(Material.BOOK, "textures/items/book_normal");
        paths.put(Material.KNOWLEDGE_BOOK, "textures/items/book_enchanted");
        paths.put(Material.SPYGLASS, "textures/items/spyglass");
        paths.put(Material.TNT, "textures/blocks/tnt_side");
        paths.put(Material.RED_TERRACOTTA, "textures/blocks/hardened_clay_stained_red");
        paths.put(Material.GREEN_TERRACOTTA, "textures/blocks/hardened_clay_stained_green");
        paths.put(Material.ECHO_SHARD, "textures/items/echo_shard");
        paths.put(Material.CRAFTING_TABLE, "textures/blocks/crafting_table_front");
        paths.put(Material.CHEST, "textures/blocks/chest_front");
        paths.put(Material.ENDER_CHEST, "textures/blocks/ender_chest_front");
        paths.put(Material.BEACON, "textures/blocks/beacon");
        paths.put(Material.NAME_TAG, "textures/items/name_tag");
        paths.put(Material.GOLD_INGOT, "textures/items/gold_ingot");
        paths.put(Material.FEATHER, "textures/items/feather");
        paths.put(Material.IRON_BARS, "textures/blocks/iron_bars");
        paths.put(Material.WHITE_WOOL, "textures/blocks/wool_colored_white");
        paths.put(Material.LIME_WOOL, "textures/blocks/wool_colored_lime");
        paths.put(Material.BOOKSHELF, "textures/blocks/bookshelf");
        paths.put(Material.RECOVERY_COMPASS, "textures/items/recovery_compass_item");
        paths.put(Material.EMERALD, "textures/items/emerald");
        paths.put(Material.DIAMOND, "textures/items/diamond");
    }

    private BedrockIcons() { }

    /** The Bedrock texture path for a material, or null when the material has no mapped image. */
    public static String path(Material material) {
        return material == null ? null : paths.get(material);
    }

    /** A button whose image comes from the material, with no image for unmapped materials. */
    public static BedrockForms.Button button(String text, Material material) {
        return new BedrockForms.Button(text, path(material));
    }
}
