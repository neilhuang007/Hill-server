package org.thehill.hill175.blueprint;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

public enum CampusGameCopy {
    TNT_RUN("hill175_quad_run", 1),
    TNT_JUMP("hill175_quad_jump", 1),
    SPLEEF("hill175_quad_spleef", 1),
    BLOCK_PARTY("hill175_quad_party", 1),
    PARKOUR("hill175_campus_parkour", 5),
    GRAND_PRIX("hill175_campus_grand_prix", 5);

    private static final String MARKER = "hill175-game-copy.txt";
    private static final Pattern CAMPUS_RELEASE = Pattern.compile("campus-context-v(\\d+)-2x");
    private record Source(Path folder, String stamp) { }
    private final String worldName;
    private final int layout;

    CampusGameCopy(String worldName, int layout) {
        this.worldName = worldName;
        this.layout = layout;
    }

    public String worldName() {
        return worldName;
    }

    public boolean hasPluginArena() {
        return this != PARKOUR && this != GRAND_PRIX;
    }

    public static boolean isProtectedCourse(World world) {
        return world != null && (PARKOUR.worldName.equals(world.getName()) || GRAND_PRIX.worldName.equals(world.getName()));
    }

    public int layoutVersion() {
        return layout;
    }

    private Source selectSource(JavaPlugin plugin, BlueprintExport approved) throws IOException {
        String id = approved.revision() + ":" + approved.folder().getFileName();
        if (this != PARKOUR && this != GRAND_PRIX) return new Source(approved.folder(), id);
        String base = mapRevision(approved.folder());
        Source selected = new Source(approved.folder(), id + ":" + base);
        var active = CAMPUS_RELEASE.matcher(base);
        if (active.matches()) {
            long newest = Long.parseLong(active.group(1));
            Path templates = plugin.getServer().getWorldContainer().toPath().resolve("world-templates");
            for (String name : List.of("hill_people_template", "hill_parkour_template")) {
                Path folder = templates.resolve(name);
                if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) continue;
                String release = mapRevision(folder);
                var staged = CAMPUS_RELEASE.matcher(release);
                if (!staged.matches()) continue;
                long version = Long.parseLong(staged.group(1));
                if (version <= newest) continue;
                BlueprintWorldFiles.validateWorld(folder);
                selected = new Source(folder, "published:" + release);
                newest = version;
            }
        }
        plugin.getLogger().info((this == PARKOUR ? "Parkour" : "Grand Prix") + " campus source: " + selected.stamp());
        return selected;
    }

    public static String mapLabel(World world) {
        String revision = mapRevision(world.getWorldFolder().toPath());
        var version = CAMPUS_RELEASE.matcher(revision);
        return version.matches() ? "Campus V" + version.group(1) : revision;
    }

    private static String mapRevision(Path folder) {
        Path metadata = folder.resolve("hill-campus-template.yml");
        if (!Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) return "unspecified";
        var yaml = YamlConfiguration.loadConfiguration(metadata.toFile());
        return yaml.getDouble("blocks-per-metre") == 2 ? yaml.getString("revision", "unspecified") : "unspecified";
    }

    public void prepare(JavaPlugin plugin, BlueprintExport approved) throws IOException {
        Source source = selectSource(plugin, approved);
        Path target = BlueprintWorldFiles.worldFolder(plugin, worldName);
        String stamp = worldName + ":" + layout + ":" + source.stamp();
        Path retained = null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(target) || !Files.isRegularFile(target.resolve(MARKER), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Refusing to replace an unrecognized world: " + target);
            }
            if (Files.readString(target.resolve(MARKER)).equals(stamp)) {
                BlueprintWorldFiles.validateWorld(target);
                return;
            }
            if (Bukkit.getWorld(worldName) != null) throw new IOException("Restart Paper to update the loaded " + worldName);
            retained = Bukkit.getWorldContainer().toPath().resolve("replaced-worlds").resolve(worldName + "-" + UUID.randomUUID());
        }
        Path staged = target.resolveSibling(worldName + ".installing-" + UUID.randomUUID());
        BlueprintWorldFiles.copyWorld(source.folder(), staged);
        try {
            Files.writeString(staged.resolve(MARKER), stamp);
            if (retained != null) {
                Files.createDirectories(retained.getParent());
                Files.move(target, retained);
            }
            try {
                Files.move(staged, target);
            } catch (IOException failure) {
                if (retained != null) Files.move(retained, target);
                throw failure;
            }
        } finally {
            BlueprintWorldFiles.deleteTree(staged);
        }
    }
}
