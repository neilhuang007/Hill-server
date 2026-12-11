package org.thehill.hill175.minigames.arena;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.sign.Side;
import org.bukkit.persistence.PersistentDataType;

/**
 * A minigame course authored offline against a frozen campus revision (scripts/campus_games), stored as a
 * gzip text resource. Each line is space separated and starts with its row type. Shared rows:
 * <ul>
 *   <li>{@code e x y z name} anchor: the campus block there must be {@code name} before anything is built;</li>
 *   <li>{@code b x y z state mode} placement of a block data string; mode {@code a} may only fill air or
 *       replaceable cover, mode {@code r} replaces terrain, pavement or foliage checked when authored;</li>
 *   <li>{@code sign x y z color glow line|line|line|line} text for a sign placed by a {@code b} row.</li>
 * </ul>
 * Every other row type belongs to the game that reads the course.
 */
public final class CourseData {
    public record Row(String type, String[] fields, String rest) {
        public int i(int index) { return Integer.parseInt(fields[index]); }
        public double d(int index) { return Double.parseDouble(fields[index]); }
        public String s(int index) { return fields[index]; }
        public int size() { return fields.length; }
    }

    private final String resource;
    private final String header;
    private final Map<String, List<Row>> rows;

    private CourseData(String resource, String header, Map<String, List<Row>> rows) {
        this.resource = resource;
        this.header = header;
        this.rows = rows;
    }

    /** Reads a course from the plugin jar. {@code expectedHeader} is matched against the first line. */
    public static CourseData read(String resource, String expectedHeader) {
        try (InputStream raw = Objects.requireNonNull(CourseData.class.getResourceAsStream(resource), resource);
             var reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(raw), StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null || !header.equals(expectedHeader)) {
                throw new IOException("Unexpected course header in " + resource + ": " + header);
            }
            Map<String, List<Row>> rows = new LinkedHashMap<>();
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] head = line.split(" ", 2);
                String type = head[0];
                String body = head.length > 1 ? head[1] : "";
                int fixed = switch (type) {
                    case "sign" -> 5;
                    default -> -1;
                };
                String rest = "";
                String[] fields;
                if (fixed > 0) {
                    String[] parts = body.split(" ", fixed + 1);
                    fields = java.util.Arrays.copyOf(parts, fixed);
                    rest = parts.length > fixed ? parts[fixed] : "";
                } else {
                    fields = body.isEmpty() ? new String[0] : body.split(" ");
                }
                rows.computeIfAbsent(type, ignored -> new ArrayList<>()).add(new Row(type, fields, rest));
            }
            return new CourseData(resource, header, rows);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("Cannot read the course " + resource, failure);
        }
    }

    public String header() {
        return header;
    }

    public List<Row> rows(String type) {
        return Collections.unmodifiableList(rows.getOrDefault(type, List.of()));
    }

    /** The text after the fixed fields of a row whose free text was joined back with spaces, e.g. a name. */
    public static String tail(Row row, int from) {
        return String.join(" ", java.util.Arrays.copyOfRange(row.fields(), Math.min(from, row.fields().length), row.fields().length));
    }

    /**
     * Builds the course once per world. The world records {@code key = version}; a world built from an older
     * version is refused rather than patched, because its campus copy must be recreated.
     * @return true if blocks were placed now, false if the world already held this version
     */
    public boolean install(World world, NamespacedKey key, int version) {
        var state = world.getPersistentDataContainer();
        Integer installed = state.get(key, PersistentDataType.INTEGER);
        if (installed != null) {
            if (installed != version) {
                throw new IllegalStateException(resource + " version " + version + " needs a fresh campus copy (world has " + installed + ")");
            }
            return false;
        }
        for (Row anchor : rows("e")) {
            Block block = world.getBlockAt(anchor.i(0), anchor.i(1), anchor.i(2));
            String found = block.getType().getKey().getKey();
            if (!found.equals(anchor.s(3))) {
                throw new IllegalStateException("This campus copy is not the revision " + resource + " was authored for: expected "
                        + anchor.s(3) + " at " + anchor.i(0) + "," + anchor.i(1) + "," + anchor.i(2) + " but found " + found);
            }
        }
        List<Row> placements = rows("b");
        List<BlockData> data = new ArrayList<>(placements.size());
        Map<String, BlockData> parsed = new LinkedHashMap<>();
        for (Row row : placements) {
            data.add(parsed.computeIfAbsent(row.s(3), Bukkit::createBlockData));
            if ("a".equals(row.s(4))) {
                Block block = world.getBlockAt(row.i(0), row.i(1), row.i(2));
                if (!block.isEmpty() && !block.isReplaceable()) {
                    throw new IllegalStateException(resource + " would overwrite " + block.getType() + " at "
                            + row.i(0) + "," + row.i(1) + "," + row.i(2) + "; the campus copy differs from the authored revision");
                }
            } else if (!"r".equals(row.s(4))) {
                throw new IllegalStateException("Unknown placement mode in " + resource + ": " + row.s(4));
            }
        }
        for (int i = 0; i < placements.size(); i++) {
            Row row = placements.get(i);
            world.getBlockAt(row.i(0), row.i(1), row.i(2)).setBlockData(data.get(i), false);
        }
        for (Row row : rows("sign")) {
            Block block = world.getBlockAt(row.i(0), row.i(1), row.i(2));
            if (!(block.getState() instanceof Sign sign)) {
                throw new IllegalStateException("No sign at " + row.i(0) + "," + row.i(1) + "," + row.i(2) + " in " + resource);
            }
            String[] lines = row.rest().split("\\|", -1);
            DyeColor color = DyeColor.valueOf(row.s(3).toUpperCase(java.util.Locale.ROOT));
            boolean glow = "1".equals(row.s(4));
            for (Side side : Side.values()) {
                var face = sign.getSide(side);
                for (int line = 0; line < 4; line++) face.line(line, Component.text(line < lines.length ? lines[line] : ""));
                face.setColor(color);
                face.setGlowingText(glow);
            }
            sign.setWaxed(true);
            sign.update(true, false);
        }
        state.set(key, PersistentDataType.INTEGER, version);
        world.save();
        return true;
    }
}
