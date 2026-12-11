package org.thehill.hill175.minigames.plugins;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The worlds BlockParty's own arenas.yml gives its arenas: the floor ({@code mundo}), the waiting room and the spectator
 * spot. The file is read as plain YAML so it still parses while those worlds are unloaded, and again whenever it changes.
 */
final class BlockPartyWorlds {
    private static final String PLUGIN = "BlockParty";
    private static final String ARENAS_FILE = "arenas.yml";
    private static final String FLOOR_WORLD = "mundo";
    private static final List<String> LOCATIONS = List.of("sala-espera", "espectadores");
    private static final String WORLD_KEY = "world_key";
    private static final String KEY_NAMESPACE = "minecraft:";

    private final List<String> arenas;
    private final Logger logger;
    private File cachedFile;
    private long cachedStamp = -1L;
    private Set<String> cachedNames = Set.of();

    BlockPartyWorlds(List<String> arenas, Logger logger) {
        this.arenas = List.copyOf(arenas);
        this.logger = logger;
    }

    /** World names of the configured arenas, or none while BlockParty or its arenas file is missing. */
    Set<String> names() {
        Plugin blockParty = Bukkit.getPluginManager().getPlugin(PLUGIN);
        if (blockParty == null) return Set.of();
        File file = new File(blockParty.getDataFolder(), ARENAS_FILE);
        long stamp = file.lastModified();
        if (!file.equals(cachedFile) || stamp != cachedStamp) {
            cachedNames = read(file);
            cachedFile = file;
            cachedStamp = stamp;
        }
        return cachedNames;
    }

    private Set<String> read(File file) {
        if (!file.isFile()) return Set.of();
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
            return worldsOf(section(root, "arenas"));
        } catch (IOException | RuntimeException failure) {
            logger.log(Level.WARNING, "Could not read the BlockParty arenas file.", failure);
            return Set.of();
        }
    }

    private Set<String> worldsOf(Map<?, ?> arenaSection) {
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<?, ?> entry : arenaSection.entrySet()) {
            if (listed(String.valueOf(entry.getKey()))) addWorlds(entry.getValue(), names);
        }
        return Set.copyOf(names);
    }

    private void addWorlds(Object arena, Set<String> names) {
        addName(names, text(arena, FLOOR_WORLD));
        for (String location : LOCATIONS) addName(names, text(section(arena, location), WORLD_KEY));
    }

    private boolean listed(String key) {
        return arenas.stream().anyMatch(arena -> arena.equalsIgnoreCase(key));
    }

    private static void addName(Set<String> names, String worldKey) {
        if (worldKey == null || worldKey.isBlank()) return;
        names.add(worldKey.startsWith(KEY_NAMESPACE) ? worldKey.substring(KEY_NAMESPACE.length()) : worldKey);
    }

    private static Map<?, ?> section(Object parent, String key) {
        return parent instanceof Map<?, ?> map && map.get(key) instanceof Map<?, ?> child ? child : Map.of();
    }

    private static String text(Object parent, String key) {
        return parent instanceof Map<?, ?> map && map.get(key) instanceof String value ? value : null;
    }
}
