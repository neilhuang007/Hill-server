package org.thehill.hill175.world;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapCursor;
import org.bukkit.map.MapCursorCollection;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.map.MinecraftFont;
import org.thehill.hill175.model.BuildRegion;

import java.awt.Color;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

public final class CampusChartMapRenderer extends MapRenderer {
    static final int MAP_SIZE = 128;
    static final int CHART_MIN_PIXEL = 9;
    static final int CHART_MAX_PIXEL = 118;
    static final Color BACKGROUND_COLOR = new Color(198, 219, 205);
    static final Color CAMPUS_FILL_COLOR = new Color(224, 214, 177);
    static final Color CAMPUS_BORDER_COLOR = new Color(74, 83, 62);
    static final Color GRID_COLOR = new Color(174, 171, 145);
    static final Color PATH_COLOR = new Color(189, 178, 145);
    static final Color NORTH_ARROW_COLOR = new Color(128, 33, 34);
    static final Color MARKER_COLOR = new Color(183, 34, 42);
    static final Color MARKER_CENTER_COLOR = new Color(255, 255, 255);

    private static final int CENTER_PIXEL = MAP_SIZE / 2;

    private static final int MARKER_ABSENT = -1;

    /** Where the "You" marker was last drawn on one player's canvas, and the cursors sent with it. */
    private static final class CanvasState {
        int markerX = MARKER_ABSENT;
        int markerY = MARKER_ABSENT;
        byte direction;
        MapCursorCollection cursors;
    }

    /** Creates the map cursors. A seam so unit tests do not need a running server for {@code MapCursor.Type}. */
    interface CursorFactory {
        MapCursor building(byte x, byte y, String caption);

        MapCursor player(byte x, byte y, byte direction);
    }

    private static final class BukkitCursors implements CursorFactory {
        @Override
        public MapCursor building(byte x, byte y, String caption) {
            return new MapCursor(x, y, (byte) 0, MapCursor.Type.BANNER_BLUE, true, Component.text(caption));
        }

        @Override
        public MapCursor player(byte x, byte y, byte direction) {
            return new MapCursor(x, y, direction, MapCursor.Type.PLAYER, true, Component.text("You"));
        }
    }

    private final BuildRegion bounds;
    private final Color[] basePixels;
    private final List<BuildingCatalog.Building> buildings;
    private final CursorFactory cursorFactory;
    private List<MapCursor> buildingCursors;
    private MapCursorCollection buildingOnlyCursors;
    private final Map<MapCanvas, CanvasState> canvasStates = new WeakHashMap<>();
    /** Palette bytes of the base chart plus building labels, captured once from the first drawn canvas. */
    private byte[] composite;

    public CampusChartMapRenderer(BuildRegion bounds) {
        this(bounds, List.of());
    }

    public CampusChartMapRenderer(BuildRegion bounds, List<BuildingCatalog.Building> buildings) {
        this(bounds, buildings, List.of());
    }

    public CampusChartMapRenderer(BuildRegion bounds, List<BuildingCatalog.Building> buildings, List<BuildRegion> editableRegions) {
        this(bounds, buildings, editableRegions, new BukkitCursors());
    }

    CampusChartMapRenderer(BuildRegion bounds, List<BuildingCatalog.Building> buildings, List<BuildRegion> editableRegions,
                           CursorFactory cursorFactory) {
        super(true);
        this.cursorFactory = Objects.requireNonNull(cursorFactory, "cursorFactory");
        this.bounds = Objects.requireNonNull(bounds, "bounds");
        this.buildings = List.copyOf(Objects.requireNonNull(buildings, "buildings"));
        this.basePixels = this.buildings.isEmpty() ? basePixels() : campusPixels();
        drawBuildings();
        for (BuildRegion part : editableRegions) {
            drawRect(basePixels, worldXToPixel(bounds, part.minX()), worldZToPixel(bounds, part.minZ()),
                    worldXToPixel(bounds, part.maxX()), worldZToPixel(bounds, part.maxZ()), new Color(30, 150, 70));
        }
    }

    /**
     * The canvas keeps its pixels between ticks, so the chart is painted once per canvas (the first
     * canvas pays for palette matching, later ones copy the captured bytes). Afterwards a tick only
     * touches pixels when the player's marker moved to another map pixel.
     */
    @Override
    public synchronized void render(MapView view, MapCanvas canvas, Player player) {
        CanvasState state = canvasStates.get(canvas);
        if (state == null) {
            state = paintChart(canvas);
            canvasStates.put(canvas, state);
        }
        updateMarker(canvas, state, player);
    }

    private CanvasState paintChart(MapCanvas canvas) {
        if (buildingOnlyCursors == null) {
            buildingCursors = createBuildingCursors();
            buildingOnlyCursors = new MapCursorCollection();
            buildingCursors.forEach(buildingOnlyCursors::addCursor);
        }
        if (composite == null) {
            paintBaseWithColors(canvas);
            composite = captureCanvas(canvas);
        } else {
            copyComposite(canvas);
        }
        CanvasState state = new CanvasState();
        state.cursors = buildingOnlyCursors;
        return state;
    }

    private void paintBaseWithColors(MapCanvas canvas) {
        for (int y = 0; y < MAP_SIZE; y++) {
            int row = y * MAP_SIZE;
            for (int x = 0; x < MAP_SIZE; x++) {
                canvas.setPixelColor(x, y, basePixels[row + x]);
            }
        }
        drawBuildingLabels(canvas);
    }

    @SuppressWarnings({"deprecation", "removal"})
    private static byte[] captureCanvas(MapCanvas canvas) {
        byte[] captured = new byte[MAP_SIZE * MAP_SIZE];
        for (int y = 0; y < MAP_SIZE; y++) {
            for (int x = 0; x < MAP_SIZE; x++) {
                captured[(y * MAP_SIZE) + x] = canvas.getPixel(x, y);
            }
        }
        return captured;
    }

    @SuppressWarnings({"deprecation", "removal"})
    private void copyComposite(MapCanvas canvas) {
        for (int y = 0; y < MAP_SIZE; y++) {
            int row = y * MAP_SIZE;
            for (int x = 0; x < MAP_SIZE; x++) {
                canvas.setPixel(x, y, composite[row + x]);
            }
        }
    }

    private void updateMarker(MapCanvas canvas, CanvasState state, Player player) {
        boolean isInChartWorld = player != null && player.getWorld() != null
                && bounds.worldName().equals(player.getWorld().getName());
        if (!isInChartWorld) {
            clearMarker(canvas, state);
            canvas.setCursors(state.cursors);
            return;
        }
        Location location = player.getLocation();
        int markerX = worldXToPixel(bounds, location.getX());
        int markerY = worldZToPixel(bounds, location.getZ());
        byte direction = cursorDirection(location.getYaw());
        boolean hasMoved = markerX != state.markerX || markerY != state.markerY;
        if (hasMoved) {
            clearMarker(canvas, state);
            drawCurrentLocation(canvas, markerX, markerY);
        }
        if (hasMoved || direction != state.direction) {
            state.markerX = markerX;
            state.markerY = markerY;
            state.direction = direction;
            state.cursors = cursorsWithMarker(markerX, markerY, direction);
        }
        canvas.setCursors(state.cursors);
    }

    private void clearMarker(MapCanvas canvas, CanvasState state) {
        if (state.markerX == MARKER_ABSENT) {
            return;
        }
        restoreCurrentLocation(canvas, state.markerX, state.markerY);
        state.markerX = MARKER_ABSENT;
        state.markerY = MARKER_ABSENT;
        state.cursors = buildingOnlyCursors;
    }

    private MapCursorCollection cursorsWithMarker(int markerX, int markerY, byte direction) {
        MapCursorCollection cursors = new MapCursorCollection();
        buildingCursors.forEach(cursors::addCursor);
        cursors.addCursor(cursorFactory.player(pixelToCursorCoordinate(markerX), pixelToCursorCoordinate(markerY), direction));
        return cursors;
    }

    private void drawBuildings() {
        for (BuildingCatalog.Building building : buildings) {
            int minX = worldXToPixel(bounds, building.minX());
            int minZ = worldZToPixel(bounds, building.minZ());
            int maxX = worldXToPixel(bounds, building.maxX());
            int maxZ = worldZToPixel(bounds, building.maxZ());
            fillRect(basePixels, minX, minZ, maxX, maxZ, CAMPUS_BORDER_COLOR);
        }
    }

    private void drawBuildingLabels(MapCanvas canvas) {
        for (ChartMarker marker : buildingMarkers()) {
            String label = Integer.toString(marker.mapNumber());
            canvas.drawText(Math.min(marker.pixelX() + 2, MAP_SIZE - MinecraftFont.Font.getWidth(label) - 1),
                    Math.min(marker.pixelZ() + 1, MAP_SIZE - MinecraftFont.Font.getHeight() - 1), MinecraftFont.Font, label);
        }
    }

    private List<MapCursor> createBuildingCursors() {
        return buildingMarkers().stream()
                .map(marker -> cursorFactory.building(pixelToCursorCoordinate(marker.pixelX()),
                        pixelToCursorCoordinate(marker.pixelZ()), marker.caption()))
                .toList();
    }

    List<ChartMarker> buildingMarkers() {
        return buildings.stream().map(building -> new ChartMarker(building.mapNumber(),
                worldXToPixel(bounds, building.centerX()), worldZToPixel(bounds, building.centerZ()),
                "#" + building.mapNumber() + " " + building.name())).toList();
    }

    record ChartMarker(int mapNumber, int pixelX, int pixelZ, String caption) {
    }

    static byte cursorDirection(float yaw) {
        return (byte) (Math.floorMod(Math.round(yaw / 22.5f), 16));
    }

    private static Color[] campusPixels() {
        Color[] pixels = new Color[MAP_SIZE * MAP_SIZE];
        Arrays.fill(pixels, BACKGROUND_COLOR);
        fillRect(pixels, CHART_MIN_PIXEL, CHART_MIN_PIXEL, CHART_MAX_PIXEL, CHART_MAX_PIXEL, CAMPUS_FILL_COLOR);
        drawRect(pixels, CHART_MIN_PIXEL, CHART_MIN_PIXEL, CHART_MAX_PIXEL, CHART_MAX_PIXEL, CAMPUS_BORDER_COLOR);
        drawNorthArrow(pixels);
        return pixels;
    }

    static int worldXToPixel(BuildRegion bounds, double worldX) {
        return coordinateToPixel(worldX, bounds.minX(), bounds.maxX());
    }

    static int worldZToPixel(BuildRegion bounds, double worldZ) {
        return coordinateToPixel(worldZ, bounds.minZ(), bounds.maxZ());
    }

    static byte pixelToCursorCoordinate(int pixel) {
        int clamped = clamp(pixel, 0, MAP_SIZE - 1);
        return (byte) ((clamped * 2) - 128);
    }

    static Color[] basePixels() {
        Color[] pixels = new Color[MAP_SIZE * MAP_SIZE];
        Arrays.fill(pixels, BACKGROUND_COLOR);
        fillRect(pixels, CHART_MIN_PIXEL, CHART_MIN_PIXEL, CHART_MAX_PIXEL, CHART_MAX_PIXEL, CAMPUS_FILL_COLOR);
        drawRect(pixels, CHART_MIN_PIXEL, CHART_MIN_PIXEL, CHART_MAX_PIXEL, CHART_MAX_PIXEL, CAMPUS_BORDER_COLOR);

        for (int step = 1; step < 4; step++) {
            int pixel = CHART_MIN_PIXEL + (int) Math.round((CHART_MAX_PIXEL - CHART_MIN_PIXEL) * (step / 4.0));
            drawVerticalLine(pixels, pixel, CHART_MIN_PIXEL + 1, CHART_MAX_PIXEL - 1, GRID_COLOR);
            drawHorizontalLine(pixels, CHART_MIN_PIXEL + 1, CHART_MAX_PIXEL - 1, pixel, GRID_COLOR);
        }

        drawVerticalLine(pixels, CENTER_PIXEL, CHART_MIN_PIXEL + 1, CHART_MAX_PIXEL - 1, PATH_COLOR);
        drawHorizontalLine(pixels, CHART_MIN_PIXEL + 1, CHART_MAX_PIXEL - 1, CENTER_PIXEL, PATH_COLOR);
        drawRect(pixels, CENTER_PIXEL - 5, CENTER_PIXEL - 5, CENTER_PIXEL + 5, CENTER_PIXEL + 5, CAMPUS_BORDER_COLOR);
        drawNorthArrow(pixels);
        return pixels;
    }

    private static int coordinateToPixel(double coordinate, int minimum, int maximum) {
        if (minimum == maximum) {
            return CENTER_PIXEL;
        }
        double normalized = (coordinate - minimum) / (double) (maximum - minimum);
        int pixel = CHART_MIN_PIXEL
                + (int) Math.round(normalized * (CHART_MAX_PIXEL - CHART_MIN_PIXEL));
        return clamp(pixel, CHART_MIN_PIXEL, CHART_MAX_PIXEL);
    }

    private static void drawCurrentLocation(MapCanvas canvas, int centerX, int centerY) {
        for (int offset = -4; offset <= 4; offset++) {
            setCanvasPixel(canvas, centerX + offset, centerY, MARKER_COLOR);
            setCanvasPixel(canvas, centerX, centerY + offset, MARKER_COLOR);
        }
        for (int x = centerX - 1; x <= centerX + 1; x++) {
            for (int y = centerY - 1; y <= centerY + 1; y++) {
                setCanvasPixel(canvas, x, y, MARKER_CENTER_COLOR);
            }
        }
        setCanvasPixel(canvas, centerX, centerY, MARKER_COLOR);
    }

    /** Puts back exactly the pixels {@link #drawCurrentLocation} covers, from the captured chart. */
    private void restoreCurrentLocation(MapCanvas canvas, int centerX, int centerY) {
        for (int offset = -4; offset <= 4; offset++) {
            restoreCanvasPixel(canvas, centerX + offset, centerY);
            restoreCanvasPixel(canvas, centerX, centerY + offset);
        }
        for (int x = centerX - 1; x <= centerX + 1; x++) {
            for (int y = centerY - 1; y <= centerY + 1; y++) {
                restoreCanvasPixel(canvas, x, y);
            }
        }
    }

    @SuppressWarnings({"deprecation", "removal"})
    private void restoreCanvasPixel(MapCanvas canvas, int x, int y) {
        if (isCanvasPixel(x, y)) {
            canvas.setPixel(x, y, composite[(y * MAP_SIZE) + x]);
        }
    }

    private static void drawNorthArrow(Color[] pixels) {
        drawVerticalLine(pixels, CENTER_PIXEL, 2, 16, NORTH_ARROW_COLOR);
        for (int offset = 0; offset <= 5; offset++) {
            setPixel(pixels, CENTER_PIXEL - offset, 7 + offset, NORTH_ARROW_COLOR);
            setPixel(pixels, CENTER_PIXEL + offset, 7 + offset, NORTH_ARROW_COLOR);
        }
        drawVerticalLine(pixels, 58, 20, 28, NORTH_ARROW_COLOR);
        drawVerticalLine(pixels, 69, 20, 28, NORTH_ARROW_COLOR);
        for (int offset = 0; offset <= 8; offset++) {
            setPixel(pixels, 59 + offset, 20 + offset, NORTH_ARROW_COLOR);
        }
    }

    private static void fillRect(Color[] pixels, int minX, int minY, int maxX, int maxY, Color color) {
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                setPixel(pixels, x, y, color);
            }
        }
    }

    private static void drawRect(Color[] pixels, int minX, int minY, int maxX, int maxY, Color color) {
        drawHorizontalLine(pixels, minX, maxX, minY, color);
        drawHorizontalLine(pixels, minX, maxX, maxY, color);
        drawVerticalLine(pixels, minX, minY, maxY, color);
        drawVerticalLine(pixels, maxX, minY, maxY, color);
    }

    private static void drawHorizontalLine(Color[] pixels, int minX, int maxX, int y, Color color) {
        for (int x = minX; x <= maxX; x++) {
            setPixel(pixels, x, y, color);
        }
    }

    private static void drawVerticalLine(Color[] pixels, int x, int minY, int maxY, Color color) {
        for (int y = minY; y <= maxY; y++) {
            setPixel(pixels, x, y, color);
        }
    }

    private static void setCanvasPixel(MapCanvas canvas, int x, int y, Color color) {
        if (isCanvasPixel(x, y)) {
            canvas.setPixelColor(x, y, color);
        }
    }

    private static void setPixel(Color[] pixels, int x, int y, Color color) {
        if (isCanvasPixel(x, y)) {
            pixels[(y * MAP_SIZE) + x] = color;
        }
    }

    private static boolean isCanvasPixel(int x, int y) {
        return x >= 0 && x < MAP_SIZE && y >= 0 && y < MAP_SIZE;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
