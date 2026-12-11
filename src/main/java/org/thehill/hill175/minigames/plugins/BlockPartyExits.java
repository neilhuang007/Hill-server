package org.thehill.hill175.minigames.plugins;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.logging.Level;

/**
 * BlockParty publishes no API for its arena exit, and it reads arenas.yml before Hill has loaded the map worlds.
 * Hill writes the exit into that file, then asks BlockParty to reload so every location resolves.
 */
final class BlockPartyExits {
    private static final String PLUGIN = "BlockParty";
    private static final String EXIT = "salida";
    private static final String ALLOWED_COMMANDS = "comandos-permitidos";

    private BlockPartyExits() {
    }

    static void apply(JavaPlugin hill, List<String> arenas, Location exit) {
        Plugin blockParty = hill.getServer().getPluginManager().getPlugin(PLUGIN);
        if (blockParty == null || !blockParty.isEnabled()) return;
        File file = new File(blockParty.getDataFolder(), "arenas.yml");
        if (!file.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        boolean changed = pointExits(yaml, arenas, exit);
        if (changed && !save(hill, yaml, file)) return;
        allowHubExits(blockParty);
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "blockparty reload");
    }

    private static void allowHubExits(Plugin blockParty) {
        List<String> allowed = blockParty.getConfig().getStringList(ALLOWED_COMMANDS);
        List<String> missing = List.of("leave", "hub", "lobby").stream().filter(command -> !allowed.contains(command)).toList();
        if (missing.isEmpty()) return;
        allowed.addAll(missing);
        blockParty.getConfig().set(ALLOWED_COMMANDS, allowed);
        blockParty.saveConfig();
    }

    private static boolean pointExits(YamlConfiguration yaml, List<String> arenas, Location exit) {
        ConfigurationSection section = yaml.getConfigurationSection("arenas");
        if (section == null) return false;
        boolean changed = false;
        for (String key : section.getKeys(false)) {
            String path = "arenas." + key + "." + EXIT;
            if (!listed(arenas, key) || HubPoint.same(yaml.getLocation(path), exit)) continue;
            yaml.set(path, exit.clone());
            changed = true;
        }
        return changed;
    }

    private static boolean listed(List<String> arenas, String key) {
        return arenas.stream().anyMatch(arena -> arena.equalsIgnoreCase(key));
    }

    private static boolean save(JavaPlugin hill, YamlConfiguration yaml, File file) {
        try {
            yaml.save(file);
            return true;
        } catch (IOException failure) {
            hill.getLogger().log(Level.WARNING, "Could not save the BlockParty arena exit.", failure);
            return false;
        }
    }
}
