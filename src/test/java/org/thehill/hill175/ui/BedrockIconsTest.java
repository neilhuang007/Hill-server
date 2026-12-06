package org.thehill.hill175.ui;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BedrockIconsTest {
    @Test
    void mappedMaterialsUseTheirVanillaBedrockTexturePath() {
        assertEquals("textures/items/arrow", BedrockIcons.path(Material.ARROW));
        assertEquals("textures/blocks/grass_side_carried", BedrockIcons.path(Material.GRASS_BLOCK));
        assertEquals("textures/items/dye_powder_silver", BedrockIcons.path(Material.LIGHT_GRAY_DYE));
        assertEquals("textures/items/recovery_compass_item", BedrockIcons.path(Material.RECOVERY_COMPASS));
        assertEquals("textures/blocks/hardened_clay_stained_green", BedrockIcons.path(Material.GREEN_TERRACOTTA));
    }

    @Test
    void unmappedMaterialsPlayerHeadsAndNullGetNoImage() {
        assertNull(BedrockIcons.path(Material.PLAYER_HEAD));
        assertNull(BedrockIcons.path(Material.DIRT));
        assertNull(BedrockIcons.path(null));
        assertNull(BedrockIcons.button("Visit", Material.PLAYER_HEAD).image());
        assertEquals("textures/items/paper", BedrockIcons.button("Notes", Material.PAPER).image());
    }
}
