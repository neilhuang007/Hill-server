package org.thehill.hill175.competition;

import java.util.Set;
import java.util.regex.Pattern;

/** Shared with WorldEdit, which is optional on a personal campus server. */
final class CampusBuildMaterials {
    static final Pattern ITEM = Pattern.compile("(?:minecraft:)?[a-z0-9_]+");
    static final Pattern BLOCK_STATE = Pattern.compile(ITEM.pattern() + "(?:\\[[a-z0-9_]+=[a-z0-9_]+(?:,[a-z0-9_]+=[a-z0-9_]+)*\\])?");
    static final Set<String> BLOCKED_BLOCKS = Set.of("minecraft:bedrock", "minecraft:barrier",
            "minecraft:command_block", "minecraft:chain_command_block", "minecraft:repeating_command_block",
            "minecraft:structure_block", "minecraft:jigsaw", "minecraft:structure_void", "minecraft:light",
            "minecraft:spawner", "minecraft:trial_spawner", "minecraft:vault", "minecraft:nether_portal",
            "minecraft:end_portal", "minecraft:end_portal_frame", "minecraft:end_gateway",
            "minecraft:test_block", "minecraft:test_instance_block", "minecraft:moving_piston", "minecraft:piston_head");

    private CampusBuildMaterials() { }
}
