package org.thehill.hill175.minigames.arena;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.thehill.hill175.blueprint.CampusGameCopy;

/**
 * The Hill Rooftop Run: a Parkour course authored offline against the V79 campus and read from
 * {@code /minigames/parkour-v4.tsv.gz}. Checkpoint {@code 0} is the start and the last checkpoint is the finish, so
 * {@link #checkpointCount()} (the checkpoints between them) is what the Parkour plugin numbers. Section {@code i} is
 * the stretch from checkpoint {@code i} to checkpoint {@code i + 1}; its guide line runs through the authored landings.
 * <ul>
 *   <li>{@code meta name...} display name;</li>
 *   <li>{@code cp i x y z yaw pitch name...} respawn pose (feet) and the title shown on reaching it;</li>
 *   <li>{@code cpz i x0 y0 z0 x1 y1 z1} inclusive block box that reaches checkpoint {@code i} (required for {@code i >= 1});</li>
 *   <li>{@code floor i y} feet below {@code y} during section {@code i} send the runner back to checkpoint {@code i};</li>
 *   <li>{@code path i x y z} ordered landings inside section {@code i}.</li>
 * </ul>
 */
public final class ParkourCourse {
    public static final String RESOURCE = "/minigames/parkour-v4.tsv.gz";
    public static final String HEADER = "hill-parkour 4 campus-context-v79-2x";
    public static final String FALLBACK_NAME = "Hill Rooftop Run";
    /** Blocks a runner may stray horizontally from the guide line of their section before they are sent back. */
    public static final double WANDER_LIMIT = 14;

    private static final int WORLD_VERSION = 4;
    private static final double TIE_TOLERANCE = 1e-6;

    private record Pose(double x, double y, double z, float yaw, float pitch, String name) {}

    private record Vertex(double x, double y, double z) {}

    private record Nearest(int segment, double distance) {}

    private record Zone(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        boolean contains(Location feet) {
            return feet.getBlockX() >= minX && feet.getBlockX() <= maxX
                    && feet.getBlockY() >= minY && feet.getBlockY() <= maxY
                    && feet.getBlockZ() >= minZ && feet.getBlockZ() <= maxZ;
        }
    }

    private final World world;
    private final String displayName;
    private final List<Pose> poses;
    private final Map<Integer, Zone> zones;
    private final double[] floors;
    private final List<List<Vertex>> guides;

    private ParkourCourse(World world, Function<String, List<CourseData.Row>> rows) {
        this.world = world;
        displayName = readName(rows.apply("meta"));
        poses = readPoses(rows.apply("cp"));
        zones = readZones(rows.apply("cpz"), poses.size() - 1);
        floors = readFloors(rows.apply("floor"), poses);
        guides = readGuides(rows.apply("path"), poses);
    }

    /**
     * Reads and validates the course, then builds it into the campus copy once. Validation happens first so a bad
     * resource never leaves a half-built world.
     */
    public static ParkourCourse install(World world) {
        String worldName = CampusGameCopy.PARKOUR.worldName();
        if (!worldName.equals(world.getName())) {
            throw new IllegalArgumentException("Campus Parkour can only be installed in " + worldName);
        }
        CourseData data = CourseData.read(RESOURCE, HEADER);
        ParkourCourse course = new ParkourCourse(world, data::rows);
        data.install(world, Objects.requireNonNull(NamespacedKey.fromString("hill175:parkour_course")), WORLD_VERSION);
        return course;
    }

    /** Reads a course without a world, so locations are compared with {@code null} worlds. */
    static ParkourCourse load(String resource, String header) {
        CourseData data = CourseData.read(resource, header);
        return new ParkourCourse(null, data::rows);
    }

    /** Builds a course from already split rows without a world. */
    static ParkourCourse parse(Function<String, List<CourseData.Row>> rows) {
        return new ParkourCourse(null, rows);
    }

    public String displayName() {
        return displayName;
    }

    public Location start() {
        return respawn(0);
    }

    /** Checkpoints between the start and the finish: the number the Parkour plugin counts. */
    public int checkpointCount() {
        return poses.size() - 2;
    }

    public String checkpointName(int index) {
        return pose(index).name();
    }

    /** The feet pose of checkpoint {@code index}; {@code checkpointCount() + 1} is the finish. */
    public Location respawn(int index) {
        Pose pose = pose(index);
        return new Location(world, pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
    }

    /** The checkpoint (1..checkpointCount) whose trigger box holds the feet block, or 0 when none does. */
    public int checkpointAt(Location feet) {
        if (!Objects.equals(feet.getWorld(), world)) return 0;
        for (int i = 1; i <= checkpointCount(); i++) {
            if (zones.get(i).contains(feet)) return i;
        }
        return 0;
    }

    public boolean finishAt(Location feet) {
        return Objects.equals(feet.getWorld(), world) && zones.get(poses.size() - 1).contains(feet);
    }

    /**
     * True when a runner working on the section after {@code currentCheckpoint} is below its floor or more than
     * {@link #WANDER_LIMIT} blocks (horizontally) from its guide line.
     */
    public boolean fell(Location feet, int currentCheckpoint) {
        if (!Objects.equals(feet.getWorld(), world)) return true;
        int section = section(currentCheckpoint);
        if (feet.getY() < floors[section]) return true;
        return nearest(guides.get(section), feet.getX(), feet.getZ()).distance() > WANDER_LIMIT;
    }

    /** The next one or two landings of the section ahead of the guide line segment the runner is on. */
    public List<Location> nextGuides(Location feet, int currentCheckpoint) {
        if (!Objects.equals(feet.getWorld(), world)) return List.of();
        List<Vertex> guide = guides.get(section(currentCheckpoint));
        int next = nearest(guide, feet.getX(), feet.getZ()).segment() + 1;
        return guide.subList(next, Math.min(guide.size(), next + 2)).stream()
                .map(vertex -> new Location(world, vertex.x(), vertex.y(), vertex.z())).toList();
    }

    private Pose pose(int index) {
        return poses.get(Objects.checkIndex(index, poses.size()));
    }

    private int section(int currentCheckpoint) {
        return Math.clamp(currentCheckpoint, 0, floors.length - 1);
    }

    private static Nearest nearest(List<Vertex> guide, double x, double z) {
        int best = 0;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i + 1 < guide.size(); i++) {
            double distance = segmentDistance(guide.get(i), guide.get(i + 1), x, z);
            if (distance > bestDistance + TIE_TOLERANCE) continue;
            best = i;
            bestDistance = Math.min(bestDistance, distance);
        }
        return new Nearest(best, bestDistance);
    }

    private static double segmentDistance(Vertex a, Vertex b, double x, double z) {
        double dx = b.x() - a.x(), dz = b.z() - a.z();
        double lengthSquared = dx * dx + dz * dz;
        double along = lengthSquared == 0 ? 0 : ((x - a.x()) * dx + (z - a.z()) * dz) / lengthSquared;
        double t = Math.clamp(along, 0.0, 1.0);
        return Math.hypot(x - (a.x() + t * dx), z - (a.z() + t * dz));
    }

    private static String readName(List<CourseData.Row> rows) {
        if (rows.isEmpty()) return FALLBACK_NAME;
        CourseData.Row row = rows.getFirst();
        boolean labelled = row.size() > 1 && "name".equals(row.s(0));
        String name = CourseData.tail(row, labelled ? 1 : 0).strip();
        return name.isEmpty() ? FALLBACK_NAME : name;
    }

    private static List<Pose> readPoses(List<CourseData.Row> rows) {
        Map<Integer, Pose> byIndex = byIndex(rows, row -> new Pose(row.d(1), row.d(2), row.d(3),
                (float) row.d(4), (float) row.d(5), CourseData.tail(row, 6).strip()));
        if (byIndex.size() < 2) throw invalid("it needs at least a start and a finish 'cp' row, found " + byIndex.size());
        int expected = 0;
        for (int index : byIndex.keySet()) {
            if (index != expected) throw invalid("checkpoints must be numbered 0.." + (byIndex.size() - 1) + " without gaps, found cp "
                    + index + " where cp " + expected + " was expected");
            expected++;
        }
        return List.copyOf(byIndex.values());
    }

    private static Map<Integer, Zone> readZones(List<CourseData.Row> rows, int last) {
        Map<Integer, Zone> zones = byIndex(rows, ParkourCourse::zone);
        for (int index : zones.keySet()) {
            if (index < 0 || index > last) throw invalid("'cpz " + index + "' does not belong to a checkpoint (0.." + last + ")");
        }
        for (int index = 1; index <= last; index++) {
            if (!zones.containsKey(index)) throw invalid("checkpoint " + index + " has no 'cpz' trigger box");
        }
        return Map.copyOf(zones);
    }

    private static Zone zone(CourseData.Row row) {
        int[] low = {floor(row.d(1)), floor(row.d(2)), floor(row.d(3))};
        int[] high = {floor(row.d(4)), floor(row.d(5)), floor(row.d(6))};
        return new Zone(Math.min(low[0], high[0]), Math.min(low[1], high[1]), Math.min(low[2], high[2]),
                Math.max(low[0], high[0]), Math.max(low[1], high[1]), Math.max(low[2], high[2]));
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private static double[] readFloors(List<CourseData.Row> rows, List<Pose> poses) {
        int sections = poses.size() - 1;
        Map<Integer, Double> byIndex = byIndex(rows, row -> row.d(1));
        double[] floors = new double[sections];
        for (int index : byIndex.keySet()) {
            if (index < 0 || index >= sections) throw invalid("'floor " + index + "' does not belong to a section (0.." + (sections - 1) + ")");
        }
        for (int section = 0; section < sections; section++) {
            Double floor = byIndex.get(section);
            if (floor == null) throw invalid("section " + section + " has no 'floor' row");
            if (floor >= poses.get(section).y()) throw invalid("floor " + section + " (" + floor + ") must be below checkpoint "
                    + section + " (y " + poses.get(section).y() + "), or runners would fall forever");
            floors[section] = floor;
        }
        return floors;
    }

    private static List<List<Vertex>> readGuides(List<CourseData.Row> rows, List<Pose> poses) {
        int sections = poses.size() - 1;
        List<List<Vertex>> guides = new ArrayList<>(sections);
        for (int section = 0; section < sections; section++) guides.add(new ArrayList<>(List.of(vertex(poses.get(section)))));
        for (CourseData.Row row : rows) {
            int section = read(row, r -> r.i(0));
            if (section < 0 || section >= sections) throw invalid("'path " + section + "' does not belong to a section (0.." + (sections - 1) + ")");
            guides.get(section).add(read(row, r -> new Vertex(r.d(1), r.d(2), r.d(3))));
        }
        for (int section = 0; section < sections; section++) guides.get(section).add(vertex(poses.get(section + 1)));
        return guides.stream().<List<Vertex>>map(List::copyOf).toList();
    }

    private static Vertex vertex(Pose pose) {
        return new Vertex(pose.x(), pose.y(), pose.z());
    }

    private static <T> Map<Integer, T> byIndex(List<CourseData.Row> rows, Function<CourseData.Row, T> reader) {
        Map<Integer, T> result = new TreeMap<>();
        for (CourseData.Row row : rows) {
            int index = read(row, r -> r.i(0));
            if (result.put(index, read(row, reader)) != null) throw invalid("'" + row.type() + " " + index + "' appears twice");
        }
        return result;
    }

    private static <T> T read(CourseData.Row row, Function<CourseData.Row, T> reader) {
        try {
            return reader.apply(row);
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException failure) {
            throw new IllegalStateException("Malformed '" + row.type() + "' row in the Parkour course: "
                    + row.type() + " " + String.join(" ", row.fields()), failure);
        }
    }

    private static IllegalStateException invalid(String problem) {
        return new IllegalStateException("The Parkour course is invalid: " + problem);
    }
}
