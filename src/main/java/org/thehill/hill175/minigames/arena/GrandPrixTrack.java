package org.thehill.hill175.minigames.arena;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.thehill.hill175.blueprint.CampusGameCopy;
import org.thehill.hill175.minigames.arena.CourseData.Row;

/**
 * The Hill Grand Prix circuit authored offline (scripts/campus_games) and read from
 * {@code /minigames/grand-prix-v5.tsv.gz}. The shared rows are applied by {@link CourseData}; this class adds the
 * race geometry: centerline, gates, grid, boost pads, DRS, guided jumps and the start lamps.
 * <p>A {@code jump id x z y vertex targetY spread ticks} row is one pad cell (surface block {@code y}): a boat on it is
 * flown to centerline vertex {@code vertex}, at most {@code spread} blocks to either side, and set down on the surface
 * block at {@code targetY} after {@code ticks} ticks. The Hunt Hill bubble pool and the Bubble Steps are jumps.
 */
public final class GrandPrixTrack {
    /** Returned by the surface lookups when a column holds no such cell. */
    public static final int NONE = Integer.MIN_VALUE;
    public static final int MAX_GRID = 6;
    private static final String RESOURCE = "/minigames/grand-prix-v5.tsv.gz";
    private static final String HEADER = "hill-grand-prix 5 campus-context-v79-2x";
    private static final NamespacedKey COURSE_KEY = Objects.requireNonNull(NamespacedKey.fromString("hill175:grand_prix_course"));
    private static final double MAX_STEP_SQUARED = 36;
    private static final double STAGING_BACK = 2;
    private static final int SEARCH_WINDOW = 24;
    private static final double SNAP_SQUARED = 144;
    private static final int MAX_VERTEX_STEP = 20;
    private static final int RESTING_LANE = -1;
    private static final int UNKNOWN_LANE = -2;

    public record Pose(double x, double y, double z, float yaw) {
        public Location at(World world) { return new Location(world, x, y, z, yaw, 0); }
    }

    /** A block column cell; {@code y} is the surface block (pads, track) or the block itself (lamps). */
    public record Cell(int x, int z, int y) { }

    /** A gate line through centerline vertex {@code vertex}, perpendicular to the track direction {@code (dx, dz)}. */
    public record Gate(int vertex, String name, double halfWidth, Pose respawn, double x, double z, double dx, double dz) { }

    /** A pad cell: {@code zone} is the index into {@link #padZones()}. */
    public record PadCell(int zone, int lane, int y) { }

    /** {@code cells.get(lane)} lists the pad cells of that lane. */
    public record PadZone(int id, int lanes, int period, List<List<Cell>> cells) {
        public int activeLane(long tick) { return (int) Math.floorMod(tick / period + id, (long) lanes); }
    }

    public record DrsZone(int id, int detect, int from, int to) {
        public boolean contains(int vertex) {
            return from <= to ? vertex >= from && vertex <= to : vertex >= from || vertex <= to;
        }
    }

    /** A guided jump: pad surface {@code y}, landing vertex and surface, lateral spread and flight time. */
    public record Jump(int id, int y, int vertex, int targetY, double spread, int ticks) { }

    /** Nearest centerline vertex and the arc length of the projected position from vertex 0. */
    public record Progress(int vertex, double arc) { }

    private record Pads(List<PadZone> zones, Map<Long, PadCell> cells) { }

    private final World world;
    private final int laps;
    private final double[] cx;
    private final double[] cz;
    private final double[] segmentLength;
    private final double[] arcAt;
    private final double totalLength;
    private final List<Gate> gates;
    private final double firstGateDistance;
    private final List<Pose> grid;
    private final Map<Long, int[]> surfaces;
    private final List<PadZone> zones;
    private final Map<Long, PadCell> padCells;
    private final int[] appliedLane;
    private final BlockData activeData;
    private final Map<Cell, BlockData> idleData = new HashMap<>();
    private final List<DrsZone> drsZones;
    private final Map<Long, Jump> jumps;
    private final List<List<Cell>> lamps;

    private GrandPrixTrack(World world, CourseData data) {
        this.world = world;
        laps = readLaps(data);
        double[][] line = readCenterline(data);
        cx = line[0];
        cz = line[1];
        int count = cx.length;
        segmentLength = new double[count];
        arcAt = new double[count];
        double total = 0;
        for (int i = 0; i < count; i++) {
            int next = (i + 1) % count;
            segmentLength[i] = Math.hypot(cx[next] - cx[i], cz[next] - cz[i]);
            if (!(segmentLength[i] > 1e-6)) {
                throw new IllegalStateException("Grand Prix centerline vertices " + i + " and " + next + " coincide");
            }
            arcAt[i] = total;
            total += segmentLength[i];
        }
        totalLength = total;
        gates = readGates(data);
        firstGateDistance = distancePastLine(arcAt[gates.getFirst().vertex()]);
        grid = readGrid(data);
        Pads pads = readPads(data);
        zones = pads.zones();
        padCells = pads.cells();
        appliedLane = new int[zones.size()];
        Arrays.fill(appliedLane, UNKNOWN_LANE);
        activeData = Material.BLUE_ICE.createBlockData();
        readIdleData(data);
        surfaces = readSurfaces(data, padCells);
        drsZones = readDrs(data);
        jumps = readJumps(data, count);
        lamps = readLamps(data);
    }

    /** Reads the course, places it once in the Grand Prix campus copy and returns the live track. */
    public static GrandPrixTrack install(World world) {
        if (!CampusGameCopy.GRAND_PRIX.worldName().equals(world.getName())) {
            throw new IllegalArgumentException("Not the Hill Grand Prix campus copy");
        }
        if (GrandPrixTrack.class.getResource(RESOURCE) == null) {
            throw new IllegalStateException("The Hill Grand Prix course " + RESOURCE + " is missing from the plugin");
        }
        CourseData data = CourseData.read(RESOURCE, HEADER);
        GrandPrixTrack track = new GrandPrixTrack(world, data);
        data.install(world, COURSE_KEY, CampusGameCopy.GRAND_PRIX.layoutVersion());
        track.verifyLamps();
        track.captureMissingIdleData();
        track.reset();
        return track;
    }

    // ---- course facts ----

    public int laps() { return laps; }
    public int vertexCount() { return cx.length; }
    public int gateCount() { return gates.size(); }
    public Gate gate(int index) { return gates.get(index); }
    public int gridSize() { return grid.size(); }
    public Pose gridSlot(int slot) { return grid.get(Objects.checkIndex(slot, grid.size())); }
    public List<DrsZone> drsZones() { return drsZones; }
    public List<PadZone> padZones() { return zones; }

    /** Where a driver waits on foot until GO: behind the slot, on the track surface when it is known there. */
    public Pose staging(int slot) {
        Pose pose = gridSlot(slot);
        double radians = Math.toRadians(pose.yaw());
        double x = pose.x() + Math.sin(radians) * STAGING_BACK;
        double z = pose.z() - Math.cos(radians) * STAGING_BACK;
        int surface = surface((int) Math.floor(x), (int) Math.floor(z), pose.y());
        return new Pose(x, surface == NONE ? pose.y() : surface + 1, z, pose.yaw());
    }

    // ---- cell lookups by block column ----

    /** Surface block of the track, landing or pad cell at this column nearest to a boat at {@code y}, or {@link #NONE}. */
    public int surface(int x, int z, double y) {
        int[] heights = surfaces.get(key(x, z));
        return heights == null ? NONE : nearest(heights[0], heights, y - 1);
    }

    public boolean onTrack(int x, int z) { return surfaces.containsKey(key(x, z)); }

    /** Track, landing, pad or jump cell. */
    public boolean inPlay(int x, int z) {
        long key = key(x, z);
        return surfaces.containsKey(key) || jumps.containsKey(key);
    }

    /** Like {@link #surface} but jump pads (such as a bubble pool) count with their own surface. */
    public int reference(int x, int z, double y) {
        int best = surface(x, z, y);
        Jump jump = jumps.get(key(x, z));
        if (jump != null) best = best == NONE ? jump.y() : nearest(best, new int[] {jump.y()}, y - 1);
        return best;
    }

    public PadCell pad(int x, int z) { return padCells.get(key(x, z)); }
    public Jump jump(int x, int z) { return jumps.get(key(x, z)); }

    // ---- centerline frame ----

    /** Unit direction of travel at a centerline vertex, as {@code {dx, dz}}. */
    public double[] direction(int vertex) {
        int count = cx.length;
        int v = Math.floorMod(vertex, count);
        double dx = cx[(v + 1) % count] - cx[Math.floorMod(v - 1, count)];
        double dz = cz[(v + 1) % count] - cz[Math.floorMod(v - 1, count)];
        double length = Math.hypot(dx, dz);
        return new double[] {dx / length, dz / length};
    }

    /** Signed offset of {@code (x, z)} from the centerline at {@code vertex}, positive to the left of travel. */
    public double lateral(int vertex, double x, double z) {
        int v = Math.floorMod(vertex, cx.length);
        double[] t = direction(v);
        return (x - cx[v]) * t[1] - (z - cz[v]) * t[0];
    }

    /** The point {@code lateral} blocks to the left of the centerline at {@code vertex}, as {@code {x, z}}. */
    public double[] point(int vertex, double lateral) {
        int v = Math.floorMod(vertex, cx.length);
        double[] t = direction(v);
        return new double[] {cx[v] + t[1] * lateral, cz[v] - t[0] * lateral};
    }

    private static int nearest(int first, int[] heights, double target) {
        int best = first;
        for (int height : heights) {
            if (Math.abs(height - target) < Math.abs(best - target)) best = height;
        }
        return best;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    // ---- progress and gates ----

    /** Nearest vertex and projected arc length. {@code hint} is the previous vertex, or negative for a full search. */
    public Progress progress(double x, double z, int hint) {
        int count = cx.length;
        int best = -1;
        double bestSquared = Double.MAX_VALUE;
        if (hint >= 0) {
            for (int offset = -SEARCH_WINDOW; offset <= SEARCH_WINDOW; offset++) {
                int vertex = Math.floorMod(hint + offset, count);
                double squared = squaredDistance(vertex, x, z);
                if (squared < bestSquared) {
                    best = vertex;
                    bestSquared = squared;
                }
            }
        }
        if (best < 0 || bestSquared > SNAP_SQUARED) {
            for (int vertex = 0; vertex < count; vertex++) {
                double squared = squaredDistance(vertex, x, z);
                if (squared < bestSquared) {
                    best = vertex;
                    bestSquared = squared;
                }
            }
        }
        return project(best, x, z);
    }

    private double squaredDistance(int vertex, double x, double z) {
        double dx = cx[vertex] - x;
        double dz = cz[vertex] - z;
        return dx * dx + dz * dz;
    }

    private Progress project(int vertex, double x, double z) {
        int before = Math.floorMod(vertex - 1, cx.length);
        double beforeT = along(before, x, z);
        double afterT = along(vertex, x, z);
        boolean useBefore = offsetSquared(before, beforeT, x, z) < offsetSquared(vertex, afterT, x, z);
        return useBefore ? new Progress(vertex, arcAt[before] + beforeT * segmentLength[before])
                : new Progress(vertex, arcAt[vertex] + afterT * segmentLength[vertex]);
    }

    private double along(int segment, double x, double z) {
        int next = (segment + 1) % cx.length;
        double dx = cx[next] - cx[segment];
        double dz = cz[next] - cz[segment];
        double t = ((x - cx[segment]) * dx + (z - cz[segment]) * dz) / (segmentLength[segment] * segmentLength[segment]);
        return Math.clamp(t, 0, 1);
    }

    private double offsetSquared(int segment, double t, double x, double z) {
        int next = (segment + 1) % cx.length;
        double px = cx[segment] + (cx[next] - cx[segment]) * t - x;
        double pz = cz[segment] + (cz[next] - cz[segment]) * t - z;
        return px * px + pz * pz;
    }

    /**
     * Distance driven past the start/finish line within the current lap. Before the first gate, drivers still
     * behind the line (grid, lap 0) get a negative distance so they rank by how close they are to it.
     */
    public double lapDistance(double arc, int nextGate) {
        double distance = distancePastLine(arc);
        if (nextGate == 0 && distance > (firstGateDistance + totalLength) / 2) distance -= totalLength;
        return distance;
    }

    private double distancePastLine(double arc) {
        double distance = arc - arcAt[gates.getLast().vertex()];
        return distance - Math.floor(distance / totalLength) * totalLength;
    }

    /** True when moving forward from vertex {@code from} to {@code to} passed {@code vertex} (wrap aware, short steps only). */
    public boolean passed(int vertex, int from, int to) {
        int count = cx.length;
        int moved = Math.floorMod(to - from, count);
        int reach = Math.floorMod(vertex - from, count);
        return moved > 0 && moved <= MAX_VERTEX_STEP && reach > 0 && reach <= moved;
    }

    /** Fraction of the move at which the boat forward-crossed the gate line, or -1 for no crossing. */
    public double crossing(int gate, double fromX, double fromZ, double toX, double toZ) {
        Gate line = gates.get(gate);
        double stepX = toX - fromX;
        double stepZ = toZ - fromZ;
        if (stepX * stepX + stepZ * stepZ > MAX_STEP_SQUARED) return -1;
        double before = (fromX - line.x()) * line.dx() + (fromZ - line.z()) * line.dz();
        double after = (toX - line.x()) * line.dx() + (toZ - line.z()) * line.dz();
        if (before >= 0 || after < 0) return -1;
        double t = -before / (after - before);
        double lateral = (fromX + stepX * t - line.x()) * -line.dz() + (fromZ + stepZ * t - line.z()) * line.dx();
        return Math.abs(lateral) <= line.halfWidth() ? t : -1;
    }

    // ---- boost pads ----

    /** Swaps each zone's blocks when its active lane changed (blue ice active, the course's own block when idle). */
    public void updatePads(long tick) {
        for (int i = 0; i < zones.size(); i++) {
            int lane = zones.get(i).activeLane(tick);
            if (appliedLane[i] != lane && paintZone(zones.get(i), lane, false)) appliedLane[i] = lane;
        }
    }

    /** Every pad lane back to the idle block the course placed there. */
    public void restPads() {
        for (int i = 0; i < zones.size(); i++) {
            if (appliedLane[i] != RESTING_LANE && paintZone(zones.get(i), RESTING_LANE, true)) appliedLane[i] = RESTING_LANE;
        }
    }

    public boolean padActive(PadCell pad, long tick) {
        return zones.get(pad.zone()).activeLane(tick) == pad.lane();
    }

    /** One list per zone with the cells of its active lane. */
    public List<List<Cell>> activeLanes(long tick) {
        List<List<Cell>> active = new ArrayList<>(zones.size());
        for (PadZone zone : zones) active.add(zone.cells().get(zone.activeLane(tick)));
        return active;
    }

    private boolean paintZone(PadZone zone, int activeLane, boolean load) {
        boolean complete = true;
        for (int lane = 0; lane < zone.lanes(); lane++) {
            boolean active = lane == activeLane;
            for (Cell cell : zone.cells().get(lane)) complete &= paint(cell, active ? activeData : idleData.get(cell), load);
        }
        return complete;
    }

    private boolean paint(Cell cell, BlockData data, boolean load) {
        if (!load && !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) return false;
        Block block = world.getBlockAt(cell.x(), cell.y(), cell.z());
        if (!block.getBlockData().equals(data)) block.setBlockData(data, false);
        return true;
    }

    private List<Cell> listPadCells() {
        return zones.stream().flatMap(zone -> zone.cells().stream()).flatMap(List::stream).toList();
    }

    /** The idle block of a pad cell is the one its {@code b} row places (a lane that was authored active counts as unknown). */
    private void readIdleData(CourseData data) {
        Set<Cell> padSet = new HashSet<>(listPadCells());
        each(data, "b", row -> {
            Cell cell = new Cell(row.i(0), row.i(2), row.i(1));
            if (!padSet.contains(cell)) return;
            BlockData placed = Bukkit.createBlockData(row.s(3));
            if (placed.getMaterial() == Material.BLUE_ICE) idleData.remove(cell);
            else idleData.put(cell, placed);
        });
    }

    /** Pad cells without a placing row keep what the world holds after the install (blue ice becomes packed ice). */
    private void captureMissingIdleData() {
        for (Cell cell : listPadCells()) {
            if (idleData.containsKey(cell)) continue;
            BlockData found = world.getBlockAt(cell.x(), cell.y(), cell.z()).getBlockData();
            idleData.put(cell, found.getMaterial() == Material.BLUE_ICE ? Material.PACKED_ICE.createBlockData() : found);
        }
    }

    // ---- start lamps ----

    public int lampSteps() { return lamps.size(); }

    public void setLamps(int step, boolean lit) {
        if (step < 0 || step >= lamps.size()) return;
        for (Cell cell : lamps.get(step)) {
            Block block = world.getBlockAt(cell.x(), cell.y(), cell.z());
            if (block.getBlockData() instanceof Lightable lamp && lamp.isLit() != lit) {
                lamp.setLit(lit);
                block.setBlockData(lamp, false);
            }
        }
    }

    public void lampsOff() {
        for (int step = 0; step < lamps.size(); step++) setLamps(step, false);
    }

    /** Lamps off and pads at rest. */
    public void reset() {
        lampsOff();
        restPads();
    }

    private void verifyLamps() {
        for (List<Cell> step : lamps) {
            for (Cell cell : step) {
                Material found = world.getBlockAt(cell.x(), cell.y(), cell.z()).getType();
                if (found != Material.REDSTONE_LAMP) {
                    throw new IllegalStateException("Grand Prix start lamp at " + cell.x() + "," + cell.y() + "," + cell.z() + " is " + found);
                }
            }
        }
    }

    // ---- reading ----

    private static void each(CourseData data, String type, Consumer<Row> reader) {
        for (Row row : data.rows(type)) {
            try {
                reader.accept(row);
            } catch (NumberFormatException | IndexOutOfBoundsException bad) {
                throw new IllegalStateException("Malformed Grand Prix row: " + type + " " + String.join(" ", row.fields()), bad);
            }
        }
    }

    private static int readLaps(CourseData data) {
        int[] found = {0};
        each(data, "meta", row -> {
            if (row.s(0).equals("laps")) found[0] = row.i(1);
        });
        if (found[0] < 1) throw new IllegalStateException("The Grand Prix course needs a 'meta laps N' row with N >= 1");
        return found[0];
    }

    private static double[][] readCenterline(CourseData data) {
        List<double[]> line = new ArrayList<>();
        each(data, "c", row -> line.add(new double[] {row.d(0), row.d(1)}));
        if (line.size() < 3) throw new IllegalStateException("The Grand Prix centerline needs at least 3 'c' vertices, found " + line.size());
        double[][] axes = new double[2][line.size()];
        for (int i = 0; i < line.size(); i++) {
            axes[0][i] = line.get(i)[0];
            axes[1][i] = line.get(i)[1];
        }
        return axes;
    }

    private List<Gate> readGates(CourseData data) {
        List<Gate> list = new ArrayList<>();
        int count = cx.length;
        each(data, "g", row -> {
            int vertex = row.i(0);
            if (vertex < 0 || vertex >= count) throw new IllegalStateException("Grand Prix gate " + list.size() + " uses centerline vertex " + vertex + " of " + count);
            double halfWidth = row.d(1);
            if (!(halfWidth > 0)) throw new IllegalStateException("Grand Prix gate " + list.size() + " needs a positive half width");
            Pose respawn = new Pose(row.d(2), row.d(3), row.d(4), (float) row.d(5));
            String name = CourseData.tail(row, 6);
            double dx = cx[(vertex + 1) % count] - cx[Math.floorMod(vertex - 1, count)];
            double dz = cz[(vertex + 1) % count] - cz[Math.floorMod(vertex - 1, count)];
            double length = Math.hypot(dx, dz);
            if (!(length > 1e-6)) throw new IllegalStateException("Grand Prix gate " + list.size() + " has no track direction");
            list.add(new Gate(vertex, name.isBlank() ? "Gate " + (list.size() + 1) : name, halfWidth, respawn,
                    cx[vertex], cz[vertex], dx / length, dz / length));
        });
        if (list.size() < 2) throw new IllegalStateException("The Grand Prix needs at least 2 gates (checkpoints and the start/finish line), found " + list.size());
        int line = list.getLast().vertex();
        int previous = 0;
        for (Gate gate : list.subList(0, list.size() - 1)) {
            int past = Math.floorMod(gate.vertex() - line, count);
            if (past <= previous) throw new IllegalStateException("Grand Prix gates must follow the centerline in race order after the start/finish line; check gate '" + gate.name() + "'");
            previous = past;
        }
        return List.copyOf(list);
    }

    private static List<Pose> readGrid(CourseData data) {
        Map<Integer, Pose> slots = new LinkedHashMap<>();
        each(data, "grid", row -> {
            Pose pose = new Pose(row.d(1), row.d(2), row.d(3), (float) row.d(4));
            if (slots.put(row.i(0), pose) != null) throw new IllegalStateException("Grand Prix grid slot " + row.i(0) + " is listed twice");
        });
        if (slots.isEmpty() || slots.size() > MAX_GRID) {
            throw new IllegalStateException("The Grand Prix grid needs 1 to " + MAX_GRID + " slots, found " + slots.size());
        }
        List<Pose> grid = new ArrayList<>();
        for (int slot = 0; slot < slots.size(); slot++) {
            Pose pose = slots.get(slot);
            if (pose == null) throw new IllegalStateException("The Grand Prix grid is missing slot " + slot);
            grid.add(pose);
        }
        return List.copyOf(grid);
    }

    private static Pads readPads(CourseData data) {
        Map<Integer, int[]> declared = new LinkedHashMap<>();
        each(data, "pz", row -> {
            int id = row.i(0);
            int lanes = row.i(1);
            int period = row.i(2);
            if (lanes < 1 || period < 1) throw new IllegalStateException("Grand Prix pad zone " + id + " needs lanes >= 1 and period >= 1");
            if (declared.put(id, new int[] {lanes, period}) != null) throw new IllegalStateException("Grand Prix pad zone " + id + " is declared twice");
        });
        Map<Integer, List<List<Cell>>> cells = new HashMap<>();
        declared.forEach((id, shape) -> {
            List<List<Cell>> lanes = new ArrayList<>();
            for (int lane = 0; lane < shape[0]; lane++) lanes.add(new ArrayList<>());
            cells.put(id, lanes);
        });
        Map<Long, PadCell> byColumn = new HashMap<>();
        List<Integer> ids = new ArrayList<>(declared.keySet());
        each(data, "pad", row -> {
            int id = row.i(0);
            int lane = row.i(1);
            List<List<Cell>> lanes = cells.get(id);
            if (lanes == null) throw new IllegalStateException("Grand Prix pad row references undeclared zone " + id);
            if (lane < 0 || lane >= lanes.size()) throw new IllegalStateException("Grand Prix pad zone " + id + " has no lane " + lane);
            Cell cell = new Cell(row.i(2), row.i(3), row.i(4));
            if (byColumn.put(key(cell.x(), cell.z()), new PadCell(ids.indexOf(id), lane, cell.y())) != null) {
                throw new IllegalStateException("Grand Prix pad cell " + cell.x() + "," + cell.z() + " is listed twice");
            }
            lanes.get(lane).add(cell);
        });
        List<PadZone> zones = new ArrayList<>();
        for (int id : ids) {
            List<List<Cell>> lanes = cells.get(id);
            if (lanes.stream().anyMatch(List::isEmpty)) throw new IllegalStateException("Grand Prix pad zone " + id + " has a lane without cells");
            zones.add(new PadZone(id, declared.get(id)[0], declared.get(id)[1], lanes.stream().map(List::copyOf).toList()));
        }
        return new Pads(List.copyOf(zones), Map.copyOf(byColumn));
    }

    private static Map<Long, int[]> readSurfaces(CourseData data, Map<Long, PadCell> pads) {
        Map<Long, TreeSet<Integer>> heights = new HashMap<>();
        Consumer<Row> track = row -> heights.computeIfAbsent(key(row.i(0), row.i(1)), ignored -> new TreeSet<>()).add(row.i(2));
        each(data, "t", track);
        each(data, "land", track);
        pads.forEach((column, pad) -> heights.computeIfAbsent(column, ignored -> new TreeSet<>()).add(pad.y()));
        if (heights.isEmpty()) throw new IllegalStateException("The Grand Prix course has no track cells ('t' rows)");
        Map<Long, int[]> surfaces = new HashMap<>();
        heights.forEach((column, set) -> surfaces.put(column, set.stream().mapToInt(Integer::intValue).toArray()));
        return Map.copyOf(surfaces);
    }

    private List<DrsZone> readDrs(CourseData data) {
        List<DrsZone> list = new ArrayList<>();
        int count = cx.length;
        each(data, "drs", row -> {
            DrsZone zone = new DrsZone(row.i(0), row.i(1), row.i(2), row.i(3));
            for (int vertex : new int[] {zone.detect(), zone.from(), zone.to()}) {
                if (vertex < 0 || vertex >= count) throw new IllegalStateException("Grand Prix DRS zone " + zone.id() + " uses vertex " + vertex + " of " + count);
            }
            list.add(zone);
        });
        return List.copyOf(list);
    }

    private static Map<Long, Jump> readJumps(CourseData data, int vertices) {
        Map<Integer, Jump> byId = new HashMap<>();
        Map<Long, Jump> cells = new HashMap<>();
        each(data, "jump", row -> {
            Jump jump = new Jump(row.i(0), row.i(3), row.i(4), row.i(5), row.d(6), row.i(7));
            if (jump.vertex() < 0 || jump.vertex() >= vertices) {
                throw new IllegalStateException("Grand Prix jump " + jump.id() + " lands at vertex " + jump.vertex() + " of " + vertices);
            }
            if (jump.ticks() < 8 || jump.ticks() > 80 || !(jump.spread() >= 0)) {
                throw new IllegalStateException("Grand Prix jump " + jump.id() + " needs 8..80 ticks and a spread >= 0");
            }
            Jump first = byId.putIfAbsent(jump.id(), jump);
            if (first != null && (first.vertex() != jump.vertex() || first.targetY() != jump.targetY()
                    || first.spread() != jump.spread() || first.ticks() != jump.ticks())) {
                throw new IllegalStateException("Grand Prix jump " + jump.id() + " cells disagree on their landing");
            }
            if (cells.put(key(row.i(1), row.i(2)), jump) != null) {
                throw new IllegalStateException("Grand Prix jump cell " + row.i(1) + "," + row.i(2) + " is listed twice");
            }
        });
        return Map.copyOf(cells);
    }

    private static List<List<Cell>> readLamps(CourseData data) {
        Map<Integer, List<Cell>> steps = new HashMap<>();
        each(data, "lamp", row -> {
            if (row.i(0) < 0 || row.i(0) > 15) throw new IllegalStateException("Grand Prix start lamp step " + row.i(0) + " is out of range");
            steps.computeIfAbsent(row.i(0), ignored -> new ArrayList<>()).add(new Cell(row.i(1), row.i(3), row.i(2)));
        });
        int count = steps.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
        List<List<Cell>> lamps = new ArrayList<>();
        for (int step = 0; step < count; step++) lamps.add(List.copyOf(steps.getOrDefault(step, List.of())));
        return List.copyOf(lamps);
    }
}
