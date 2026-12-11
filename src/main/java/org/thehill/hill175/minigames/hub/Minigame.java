package org.thehill.hill175.minigames.hub;

import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

enum Minigame {
    TNT_RUN("tnt_run", "TNT Run", Material.TNT, "Keep moving as the ground falls away beside Athey or Wendell.",
            List.of("AtheyQuad", "WendellQuad"), List.of("TNTRun_reloaded")),
    TNT_JUMP("tnt_jump", "TNT Jump", Material.GOLD_BLOCK, "Use the gold plates on the Athey and Wendell courts to clear the gaps.",
            List.of("AtheySteps", "WendellSteps"), List.of("TNTRun_reloaded", "JumpPad")),
    SPLEEF("spleef", "Spleef", Material.DIAMOND_SHOVEL, "Dig the snow out from under your rivals beside Wendell. Last one standing wins.",
            List.of("WendellSnow"), List.of("Spleef_reloaded")),
    BLOCK_PARTY("block_party", "Block Party", Material.MAGENTA_WOOL, "Find the called color before the dance floor drops at Athey’s Winter Ball.",
            List.of("AtheyWinterBall"), List.of("BlockParty")),
    PARKOUR("parkour", "Parkour", Material.LEATHER_BOOTS, "Climb Athey from the Quad: porch scaffold, ridge chimneys and cupola, fire escape, garden walls, then up the Chapel tower.",
            List.of(), List.of("Parkour")),
    F1_BOATS("f1_boats", "F1 Boat Racing", Material.OAK_BOAT, "The Hill Grand Prix: from Athey down Hunt Hill to the Arts Center, up the Bubble Steps and over the Wendell Skyway.",
            List.of(), List.of());

    final String id;
    final String title;
    final Material icon;
    final String description;
    final List<String> defaultArenas;
    final List<String> plugins;

    Minigame(String id, String title, Material icon, String description, List<String> defaultArenas, List<String> plugins) {
        this.id = id;
        this.title = title;
        this.icon = icon;
        this.description = description;
        this.defaultArenas = defaultArenas;
        this.plugins = plugins;
    }

    /** Solo games start at once for each player. Every other game waits in the hub queue until a round can form. */
    boolean solo() {
        return this == PARKOUR;
    }

    /** The published plugin's arena names for this game; {@code minigames.arenas.<id>} overrides the defaults. */
    List<String> arenas(FileConfiguration config) {
        List<String> configured = config.getStringList("minigames.arenas." + id);
        return configured.isEmpty() ? defaultArenas : List.copyOf(configured);
    }

    static Optional<Minigame> find(String text) {
        String wanted = text.strip().toLowerCase(Locale.ROOT).replace('-', '_');
        return Stream.of(values()).filter(game -> game.id.equals(wanted)).findFirst();
    }
}
