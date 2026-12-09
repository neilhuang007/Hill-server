package org.thehill.hill175.minigames.hub;

import org.bukkit.Material;

enum Minigame {
    SPLEEF("spleef", "Spleef", Material.DIAMOND_SHOVEL, "Break snow under other players and be the last one standing."),
    TNT_JUMP("tnt_jump", "TNT Jump", Material.TNT, "Use your Blast Charge to jump from platform to platform."),
    TNT_RUN("tnt_run", "TNT Run", Material.SAND, "Keep moving as the floor disappears behind you."),
    BLOCK_PARTY("block_party", "Block Party", Material.MAGENTA_WOOL, "Find the called color before the floor drops.");

    final String id;
    final String title;
    final Material icon;
    final String description;

    Minigame(String id, String title, Material icon, String description) {
        this.id = id;
        this.title = title;
        this.icon = icon;
        this.description = description;
    }
}
