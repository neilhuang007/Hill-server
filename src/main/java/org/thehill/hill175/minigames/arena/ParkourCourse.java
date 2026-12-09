package org.thehill.hill175.minigames.arena;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;

public final class ParkourCourse {
    static final String CREDIT = "Parkour Masters by Nordic_Studios";
    static final String RESOURCE = "/minigames/parkour/parkour-masters.tsv.gz";

    private static final int LANE_CENTER = -2;
    private static final int START_Z = 8;
    private static final List<Integer> CHECKPOINTS = List.of(-28, -64, -100, -136);
    private static final int FINISH_Z = -172;
    private static final double FALL_HEIGHT = -4.1;

    private final World world;
    private final int originX;
    private final int originY;
    private final int originZ;

    ParkourCourse(World world, int originX, int originY, int originZ) {
        this.world = world;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
    }

    public static ParkourCourse install(World world, int originX, int originY, int originZ) {
        try (var source = ParkourCourse.class.getResourceAsStream(RESOURCE)) {
            if (source == null) throw new IOException("Missing " + RESOURCE);
            try (var reader = new BufferedReader(
                    new InputStreamReader(new GZIPInputStream(source), StandardCharsets.US_ASCII))) {
                Map<String, BlockData> palette = new HashMap<>();
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] fields = line.split("\t", 4);
                    int x = originX + Integer.parseInt(fields[0]);
                    int y = originY + Integer.parseInt(fields[1]);
                    int z = originZ + Integer.parseInt(fields[2]);
                    BlockData data = palette.computeIfAbsent(fields[3], Bukkit::createBlockData);
                    world.getBlockAt(x, y, z).setBlockData(data, false);
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Could not load " + CREDIT, exception);
        }
        return new ParkourCourse(world, originX, originY, originZ);
    }

    public Location start() {
        return facingCourse(START_Z);
    }

    public int checkpointCount() {
        return CHECKPOINTS.size();
    }

    public Location respawn(int checkpoint) {
        return checkpoint == 0 ? start() : facingCourse(CHECKPOINTS.get(checkpoint - 1));
    }

    public int checkpointAt(Location position) {
        if (!onDeck(position)) return 0;
        int z = position.getBlockZ() - originZ;
        for (int index = 0; index < CHECKPOINTS.size(); index++) {
            if (Math.abs(z - CHECKPOINTS.get(index)) <= 1) return index + 1;
        }
        return 0;
    }

    public boolean finishAt(Location position) {
        return onDeck(position) && position.getBlockX() == originX + LANE_CENTER
                && position.getBlockZ() == originZ + FINISH_Z;
    }

    public boolean fell(Location position) {
        int x = position.getBlockX() - originX;
        int z = position.getBlockZ() - originZ;
        return !Objects.equals(position.getWorld(), world) || position.getY() < originY + FALL_HEIGHT
                || x < -5 || x > 1 || z < FINISH_Z - 1 || z > START_Z + 1;
    }

    private Location facingCourse(int z) {
        return new Location(world, originX + LANE_CENTER + 0.5, originY, originZ + z + 0.5, 180, 0);
    }

    private boolean onDeck(Location position) {
        int x = position.getBlockX() - originX;
        return Objects.equals(position.getWorld(), world) && position.getBlockY() == originY && x >= -4 && x <= 0;
    }
}
