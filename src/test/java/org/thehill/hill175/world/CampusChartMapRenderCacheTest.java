package org.thehill.hill175.world;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapCursor;
import org.bukkit.map.MapCursorCollection;
import org.bukkit.map.MapFont;
import org.bukkit.map.MapPalette;
import org.bukkit.map.MapView;
import org.bukkit.map.MinecraftFont;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.model.BuildRegion;

import java.awt.Color;
import java.awt.Image;
import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The chart is painted once per canvas; later ticks only touch the few pixels of the moving "You" marker. */
@SuppressWarnings({"deprecation", "removal"})
class CampusChartMapRenderCacheTest {
    private static final BuildRegion CAMPUS = new BuildRegion("hill_campus", -300, 60, -1_700, 1_400, 130, 200);
    private static final List<BuildingCatalog.Building> BUILDINGS = List.of(
            new BuildingCatalog.Building("chapel", "Alumni Chapel", 6, -20, -25, 30, 60),
            new BuildingCatalog.Building("library", "Library", 12, 900, -1_500, 940, -1_460),
            new BuildingCatalog.Building("corner", "Corner Hall", 13, 1_390, 190, 1_400, 200));

    private static final CampusChartMapRenderer.CursorFactory CURSORS = new CampusChartMapRenderer.CursorFactory() {
        @Override public MapCursor building(byte x, byte y, String caption) { return cursor(x, y, (byte) 0, caption); }
        @Override public MapCursor player(byte x, byte y, byte direction) { return cursor(x, y, direction, "You"); }

        private MapCursor cursor(byte x, byte y, byte direction, String caption) {
            MapCursor cursor = mock(MapCursor.class);
            when(cursor.getX()).thenReturn(x);
            when(cursor.getY()).thenReturn(y);
            when(cursor.getDirection()).thenReturn(direction);
            when(cursor.getCaption()).thenReturn(caption);
            return cursor;
        }
    };

    private final World campusWorld = world("hill_campus");
    private final World otherWorld = world("hill_hub");

    private static World world(String name) {
        World world = mock(World.class);
        when(world.getName()).thenReturn(name);
        return world;
    }

    private Player player(World world, double x, double z, float yaw) {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(world);
        when(player.getLocation()).thenReturn(new Location(world, x, 70, z, yaw, 0));
        return player;
    }

    private CampusChartMapRenderer renderer() {
        return new CampusChartMapRenderer(CAMPUS, BUILDINGS, List.of(new BuildRegion("hill_campus", 0, 60, 0, 40, 130, 40)), CURSORS);
    }

    @Test
    void incrementalRenderingMatchesAFullRepaintForAMovingPlayer() throws Exception {
        CampusChartMapRenderer renderer = renderer();
        FakeCanvas reused = new FakeCanvas();
        Object[][] steps = {
                {campusWorld, 10.0, 10.0, 0f}, {campusWorld, 10.0, 10.0, 90f}, {campusWorld, 400.0, -800.0, 45f},
                {campusWorld, 905.0, -1_480.0, 180f}, {otherWorld, 0.0, 0.0, 0f}, {campusWorld, -9_999.0, 9_999.0, -90f},
                {campusWorld, 1_399.0, 199.0, 10f}, {campusWorld, 20.0, 20.0, 0f}};

        for (Object[] step : steps) {
            Player player = player((World) step[0], (Double) step[1], (Double) step[2], (Float) step[3]);
            renderer.render(null, reused, player);

            FakeCanvas expected = fullRepaint(renderer, player);
            assertArrayEquals(expected.buffer, reused.buffer, "pixels after step " + java.util.Arrays.toString(step));
            assertCursorsMatch(expected.getCursors(), reused.getCursors());
        }
    }

    @Test
    void ticksAfterTheFirstDoNoPixelWorkWhileThePlayerStaysOnTheSameMapPixel() {
        CampusChartMapRenderer renderer = renderer();
        FakeCanvas canvas = new FakeCanvas();
        Player player = player(campusWorld, 400.0, -800.0, 0f);

        renderer.render(null, canvas, player);
        int firstPaintWrites = canvas.pixelWrites;
        assertTrue(firstPaintWrites >= CampusChartMapRenderer.MAP_SIZE * CampusChartMapRenderer.MAP_SIZE);
        canvas.pixelWrites = 0;
        for (int tick = 0; tick < 200; tick++) {
            when(player.getLocation()).thenReturn(new Location(campusWorld, 400.1, 70, -800.1, (tick % 16) * 22.5f, 0));
            renderer.render(null, canvas, player);
        }

        assertEquals(0, canvas.pixelWrites, "no per-pixel work on later ticks, even while the heading changes");

        when(player.getLocation()).thenReturn(new Location(campusWorld, 900.0, 70, -300.0, 0, 0));
        renderer.render(null, canvas, player);
        assertTrue(canvas.pixelWrites > 0 && canvas.pixelWrites < 100, "moving redraws only the marker, not the chart");
    }

    @Test
    void theSecondPlayersCanvasCopiesCapturedBytesInsteadOfMatchingTheChartPaletteAgain() {
        CampusChartMapRenderer renderer = renderer();
        FakeCanvas first = new FakeCanvas();
        FakeCanvas second = new FakeCanvas();

        renderer.render(null, first, player(otherWorld, 0, 0, 0));
        renderer.render(null, second, player(otherWorld, 0, 0, 0));

        assertTrue(first.colorMatches >= CampusChartMapRenderer.MAP_SIZE * CampusChartMapRenderer.MAP_SIZE);
        assertEquals(0, second.colorMatches);
        assertArrayEquals(first.buffer, second.buffer);
    }

    @Test
    void aReplacedCanvasForTheSamePlayerIsPaintedAgain() {
        CampusChartMapRenderer renderer = renderer();
        Player player = player(campusWorld, 400.0, -800.0, 0f);
        FakeCanvas original = new FakeCanvas();
        renderer.render(null, original, player);

        FakeCanvas replacement = new FakeCanvas();
        renderer.render(null, replacement, player);

        assertArrayEquals(original.buffer, replacement.buffer);
    }

    @Test
    void rendersWithoutAPlayerAsAPlainChartWithBuildingMarkersOnly() throws Exception {
        CampusChartMapRenderer renderer = renderer();
        FakeCanvas canvas = new FakeCanvas();

        renderer.render(null, canvas, null);

        assertArrayEquals(fullRepaint(renderer, null).buffer, canvas.buffer);
        assertEquals(BUILDINGS.size(), canvas.getCursors().size());
    }

    private static void assertCursorsMatch(MapCursorCollection expected, MapCursorCollection actual) {
        assertEquals(expected.size(), actual.size());
        for (int index = 0; index < expected.size(); index++) {
            MapCursor want = expected.getCursor(index);
            MapCursor got = actual.getCursor(index);
            assertEquals(want.getX(), got.getX());
            assertEquals(want.getY(), got.getY());
            assertEquals(want.getDirection(), got.getDirection());
            assertEquals(want.getCaption(), got.getCaption());
        }
    }

    /** The behaviour before caching: repaint every pixel, labels and the marker on a blank canvas, on every render. */
    private FakeCanvas fullRepaint(CampusChartMapRenderer renderer, Player player) throws Exception {
        Field baseField = CampusChartMapRenderer.class.getDeclaredField("basePixels");
        baseField.setAccessible(true);
        Color[] base = (Color[]) baseField.get(renderer);
        FakeCanvas canvas = new FakeCanvas();
        for (int y = 0; y < CampusChartMapRenderer.MAP_SIZE; y++) {
            for (int x = 0; x < CampusChartMapRenderer.MAP_SIZE; x++) {
                canvas.setPixelColor(x, y, base[(y * CampusChartMapRenderer.MAP_SIZE) + x]);
            }
        }
        MapCursorCollection cursors = new MapCursorCollection();
        for (CampusChartMapRenderer.ChartMarker marker : renderer.buildingMarkers()) {
            String label = Integer.toString(marker.mapNumber());
            canvas.drawText(Math.min(marker.pixelX() + 2, CampusChartMapRenderer.MAP_SIZE - MinecraftFont.Font.getWidth(label) - 1),
                    Math.min(marker.pixelZ() + 1, CampusChartMapRenderer.MAP_SIZE - MinecraftFont.Font.getHeight() - 1), MinecraftFont.Font, label);
            cursors.addCursor(CURSORS.building(CampusChartMapRenderer.pixelToCursorCoordinate(marker.pixelX()),
                    CampusChartMapRenderer.pixelToCursorCoordinate(marker.pixelZ()), marker.caption()));
        }
        if (player != null && player.getWorld() != null && CAMPUS.worldName().equals(player.getWorld().getName())) {
            Location location = player.getLocation();
            int markerX = CampusChartMapRenderer.worldXToPixel(CAMPUS, location.getX());
            int markerY = CampusChartMapRenderer.worldZToPixel(CAMPUS, location.getZ());
            drawMarker(canvas, markerX, markerY);
            cursors.addCursor(CURSORS.player(CampusChartMapRenderer.pixelToCursorCoordinate(markerX),
                    CampusChartMapRenderer.pixelToCursorCoordinate(markerY), CampusChartMapRenderer.cursorDirection(location.getYaw())));
        }
        canvas.setCursors(cursors);
        return canvas;
    }

    private static void drawMarker(MapCanvas canvas, int centerX, int centerY) {
        for (int offset = -4; offset <= 4; offset++) {
            canvas.setPixelColor(centerX + offset, centerY, CampusChartMapRenderer.MARKER_COLOR);
            canvas.setPixelColor(centerX, centerY + offset, CampusChartMapRenderer.MARKER_COLOR);
        }
        for (int x = centerX - 1; x <= centerX + 1; x++) {
            for (int y = centerY - 1; y <= centerY + 1; y++) {
                canvas.setPixelColor(x, y, CampusChartMapRenderer.MARKER_CENTER_COLOR);
            }
        }
        canvas.setPixelColor(centerX, centerY, CampusChartMapRenderer.MARKER_COLOR);
    }

    /** Keeps its pixels between renders like Bukkit's per player canvas, and counts the writes it receives. */
    private static final class FakeCanvas implements MapCanvas {
        final byte[] buffer = new byte[CampusChartMapRenderer.MAP_SIZE * CampusChartMapRenderer.MAP_SIZE];
        int pixelWrites;
        int colorMatches;
        private MapCursorCollection cursors = new MapCursorCollection();

        private static boolean inBounds(int x, int y) {
            return x >= 0 && y >= 0 && x < CampusChartMapRenderer.MAP_SIZE && y < CampusChartMapRenderer.MAP_SIZE;
        }

        @Override public MapView getMapView() { return null; }
        @Override public MapCursorCollection getCursors() { return cursors; }
        @Override public void setCursors(MapCursorCollection cursors) { this.cursors = cursors; }

        @Override public void setPixelColor(int x, int y, Color color) {
            if (!inBounds(x, y)) return;
            pixelWrites++;
            colorMatches++;
            buffer[(y * CampusChartMapRenderer.MAP_SIZE) + x] = color == null ? -1 : MapPalette.matchColor(color);
        }

        @Override public Color getPixelColor(int x, int y) { return MapPalette.getColor(getPixel(x, y)); }
        @Override public Color getBasePixelColor(int x, int y) { return getPixelColor(x, y); }

        @Override public void setPixel(int x, int y, byte color) {
            if (!inBounds(x, y)) return;
            pixelWrites++;
            buffer[(y * CampusChartMapRenderer.MAP_SIZE) + x] = color;
        }

        @Override public byte getPixel(int x, int y) {
            return inBounds(x, y) ? buffer[(y * CampusChartMapRenderer.MAP_SIZE) + x] : 0;
        }

        @Override public byte getBasePixel(int x, int y) { return getPixel(x, y); }
        @Override public void drawImage(int x, int y, Image image) { throw new UnsupportedOperationException(); }

        @Override public void drawText(int x, int y, MapFont font, String text) {
            int cursorX = x;
            for (int index = 0; index < text.length(); index++) {
                MapFont.CharacterSprite sprite = font.getChar(text.charAt(index));
                for (int row = 0; row < font.getHeight(); row++) {
                    for (int column = 0; column < sprite.getWidth(); column++) {
                        if (sprite.get(row, column)) setPixel(cursorX + column, y + row, MapPalette.DARK_GRAY);
                    }
                }
                cursorX += sprite.getWidth() + 1;
            }
        }
    }
}
