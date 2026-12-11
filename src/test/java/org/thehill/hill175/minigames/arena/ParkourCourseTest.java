package org.thehill.hill175.minigames.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * The synthetic course is a small L-shaped run: three checkpoints (start, one in between, finish), two sections.
 * Section 0 runs east along z=0.5 from x=0.5 to x=10.5; section 1 continues east to x=20.5, then turns south.
 * {@code src/test/resources/minigames/parkour-test.tsv.gz} holds exactly {@link #COURSE_TEXT}.
 */
class ParkourCourseTest {
    private static final String TEST_RESOURCE = "/minigames/parkour-test.tsv.gz";
    private static final String COURSE_TEXT = """
            hill-parkour 4 campus-context-v79-2x
            meta Test Rooftop Run
            e 0 69 0 stone_bricks
            b 0 70 0 minecraft:stone_bricks r
            cp 0 0.5 70 0.5 90 0 Start Roof
            cp 1 10.5 72 0.5 90 0 Chapel Roof
            cp 2 20.5 72 10.5 180 5 Finish Garden
            cpz 0 0 70 0 0 70 0
            cpz 1 9 72 0 11 72 1
            cpz 2 19 72 9 21 72 11
            floor 0 66
            floor 1 68
            path 0 5.5 70 0.5
            path 1 15.5 72 0.5
            path 1 20.5 72 5.5
            """;

    private static ParkourCourse course() {
        return ParkourCourse.parse(rows(COURSE_TEXT));
    }

    @Test
    void committedTestResourceMatchesTheDocumentedCourse() throws IOException {
        try (InputStream raw = ParkourCourseTest.class.getResourceAsStream(TEST_RESOURCE)) {
            String text = new String(new GZIPInputStream(raw).readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(COURSE_TEXT, text);
        }
        ParkourCourse loaded = ParkourCourse.load(TEST_RESOURCE, ParkourCourse.HEADER);
        assertEquals("Test Rooftop Run", loaded.displayName());
        assertEquals(1, loaded.checkpointCount());
    }

    @Test
    void readingFailsClearlyWhenTheResourceIsMissingOrFromAnotherLayout() {
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> ParkourCourse.load("/minigames/no-such-parkour.tsv.gz", ParkourCourse.HEADER));
        assertTrue(missing.getMessage().contains("/minigames/no-such-parkour.tsv.gz"), missing.getMessage());
        IllegalStateException header = assertThrows(IllegalStateException.class,
                () -> ParkourCourse.load(TEST_RESOURCE, "hill-parkour 3 older"));
        assertInstanceOf(IOException.class, header.getCause());
    }

    @Test
    void installRefusesEveryWorldButTheParkourCopy() {
        World other = mock(World.class);
        when(other.getName()).thenReturn("world");
        assertThrows(IllegalArgumentException.class, () -> ParkourCourse.install(other));
    }

    @Test
    void parsesNamesPosesAndCheckpointNumbering() {
        ParkourCourse course = course();
        assertEquals("Test Rooftop Run", course.displayName());
        assertEquals(1, course.checkpointCount());
        assertEquals("Start Roof", course.checkpointName(0));
        assertEquals("Chapel Roof", course.checkpointName(1));
        assertEquals("Finish Garden", course.checkpointName(2));
        assertEquals(course.respawn(0), course.start());
        assertEquals(new Location(null, 10.5, 72, 0.5, 90, 0), course.respawn(1));
        Location finish = course.respawn(2);
        assertEquals(180f, finish.getYaw());
        assertEquals(5f, finish.getPitch());
        course.start().setX(99);
        assertEquals(0.5, course.start().getX(), "respawn poses are handed out as copies");
        assertThrows(IndexOutOfBoundsException.class, () -> course.respawn(3));
    }

    @Test
    void displayNameFallsBackAndAcceptsALabelledName() {
        String noMeta = COURSE_TEXT.replace("meta Test Rooftop Run\n", "");
        assertEquals(ParkourCourse.FALLBACK_NAME, ParkourCourse.parse(rows(noMeta)).displayName());
        assertEquals(ParkourCourse.FALLBACK_NAME, ParkourCourse.parse(rows(COURSE_TEXT.replace("meta Test Rooftop Run", "meta"))).displayName());
        assertEquals("Hill Rooftop Run", ParkourCourse.parse(rows(COURSE_TEXT.replace("Test Rooftop Run", "name Hill Rooftop Run"))).displayName());
    }

    @Test
    void checkpointLookupUsesTheFeetBlockInsideTheTriggerBox() {
        ParkourCourse course = course();
        assertEquals(1, course.checkpointAt(at(10.5, 72, 0.5)));
        assertEquals(1, course.checkpointAt(at(9.0, 72.5, 1.99)), "slab height is still the same feet block");
        assertEquals(1, course.checkpointAt(at(11.99, 72, 0)));
        assertEquals(0, course.checkpointAt(at(12.0, 72, 0.5)));
        assertEquals(0, course.checkpointAt(at(10.5, 73, 0.5)));
        assertEquals(0, course.checkpointAt(at(10.5, 71.99, 0.5)));
        assertEquals(0, course.checkpointAt(course.start()), "the start is not an intermediate checkpoint");
        assertEquals(0, course.checkpointAt(course.respawn(2)), "the finish is not an intermediate checkpoint");
        assertEquals(0, course.checkpointAt(new Location(mock(World.class), 10.5, 72, 0.5)));
    }

    @Test
    void finishUsesTheLastCheckpointBox() {
        ParkourCourse course = course();
        assertTrue(course.finishAt(course.respawn(2)));
        assertTrue(course.finishAt(at(19.0, 72, 9.0)));
        assertFalse(course.finishAt(at(19.0, 73, 9.0)));
        assertFalse(course.finishAt(course.start()));
        assertFalse(course.finishAt(course.respawn(1)));
        assertFalse(course.finishAt(new Location(mock(World.class), 20.5, 72, 10.5)));
    }

    @Test
    void triggerBoxCornersMayBeGivenInEitherOrder() {
        ParkourCourse course = ParkourCourse.parse(rows(COURSE_TEXT.replace("cpz 1 9 72 0 11 72 1", "cpz 1 11 72 1 9 72 0")));
        assertEquals(1, course.checkpointAt(at(10.5, 72, 0.5)));
    }

    @Test
    void fallingBelowTheSectionFloorSendsTheRunnerBack() {
        ParkourCourse course = course();
        assertFalse(course.fell(at(5.5, 66, 0.5), 0), "the floor itself is still safe");
        assertTrue(course.fell(at(5.5, 65.99, 0.5), 0));
        assertFalse(course.fell(at(5.5, 67.9, 0.5), 0));
        assertTrue(course.fell(at(15.5, 67.9, 0.5), 1), "section 1 has a higher floor");
        assertFalse(course.fell(at(15.5, 68, 0.5), 1));
    }

    @Test
    void wanderingMoreThanFourteenBlocksFromTheGuideLineSendsTheRunnerBack() {
        ParkourCourse course = course();
        assertFalse(course.fell(at(5.5, 70, 0.5 + 13.9), 0));
        assertTrue(course.fell(at(5.5, 70, 0.5 + 14.1), 0));
        assertFalse(course.fell(at(5.5, 70, 0.5 - 13.9), 0), "both sides of the line count");
        assertTrue(course.fell(at(5.5, 70, 0.5 - 14.1), 0));
        assertFalse(course.fell(at(0.5 - 13.9, 70, 0.5), 0), "the ends of the line are round");
        assertTrue(course.fell(at(0.5 - 14.1, 70, 0.5), 0));
        assertFalse(course.fell(at(20.5 + 13.9, 72, 5.5), 1));
        assertTrue(course.fell(at(20.5 + 14.1, 72, 5.5), 1));
        assertTrue(course.fell(at(-10, 70, 0.5), 1), "far from section 1's line even though it is on section 0's");
        assertFalse(course.fell(at(-10, 70, 0.5), 0));
    }

    @Test
    void checkpointsOutsideTheSectionsAreClampedAndOtherWorldsAlwaysFall() {
        ParkourCourse course = course();
        assertTrue(course.fell(at(15.5, 67.9, 0.5), 2), "the finish belongs to the last section");
        assertTrue(course.fell(at(15.5, 67.9, 0.5), 99));
        assertFalse(course.fell(at(5.5, 70, 0.5), -4), "negative checkpoints belong to the first section");
        assertTrue(course.fell(at(5.5, 65, 0.5), -4));
        assertTrue(course.fell(new Location(mock(World.class), 5.5, 70, 0.5), 0));
        assertTrue(course.nextGuides(new Location(mock(World.class), 5.5, 70, 0.5), 0).isEmpty());
    }

    @Test
    void nextGuidesListTheNextTwoLandingsInOrder() {
        ParkourCourse course = course();
        assertGuides(course.nextGuides(course.start(), 0), 5.5, 70, 0.5, 10.5, 72, 0.5);
        assertGuides(course.nextGuides(at(2, 70, 0.5), 0), 5.5, 70, 0.5, 10.5, 72, 0.5);
        assertGuides(course.nextGuides(at(7, 70, 0.5), 0), 10.5, 72, 0.5);
        assertGuides(course.nextGuides(course.respawn(1), 1), 15.5, 72, 0.5, 20.5, 72, 5.5);
        assertGuides(course.nextGuides(at(12, 72, 0.5), 1), 15.5, 72, 0.5, 20.5, 72, 5.5);
    }

    @Test
    void standingOnALandingAdvancesTheGuidesPastIt() {
        ParkourCourse course = course();
        assertGuides(course.nextGuides(at(5.5, 70, 0.5), 0), 10.5, 72, 0.5);
        assertGuides(course.nextGuides(at(15.5, 72, 0.5), 1), 20.5, 72, 5.5, 20.5, 72, 10.5);
        assertGuides(course.nextGuides(at(20.5, 72, 5.5), 1), 20.5, 72, 10.5);
    }

    @Test
    void lastGuideIsTheCheckpointThatEndsTheSection() {
        ParkourCourse course = course();
        assertGuides(course.nextGuides(at(20.5, 72, 8), 1), 20.5, 72, 10.5);
        assertGuides(course.nextGuides(at(20.5, 72, 8), 7), 20.5, 72, 10.5);
        assertGuides(course.nextGuides(at(60, 72, 8), 1), 20.5, 72, 10.5);
    }

    @Test
    void guidesAreFreshLocationsInTheCourseWorld() {
        ParkourCourse course = course();
        Location guide = course.nextGuides(course.start(), 0).getFirst();
        guide.setX(500);
        assertEquals(5.5, course.nextGuides(course.start(), 0).getFirst().getX());
        assertEquals(course.start().getWorld(), guide.getWorld());
    }

    @Test
    void rejectsCoursesWithoutAStartAndFinish() {
        assertInvalid(drop("cp 1 ", drop("cp 2 ", COURSE_TEXT)), "at least a start and a finish");
        assertInvalid(withoutRows(COURSE_TEXT, "cp"), "at least a start and a finish");
    }

    @Test
    void rejectsCheckpointNumberingWithGapsOrDuplicates() {
        assertInvalid(COURSE_TEXT.replace("cp 2 ", "cp 3 "), "without gaps, found cp 3 where cp 2 was expected");
        assertInvalid(COURSE_TEXT.replace("cp 0 ", "cp 1 "), "'cp 1' appears twice");
        assertInvalid(COURSE_TEXT.replace("cp 0 ", "cp 4 "), "found cp 1 where cp 0 was expected");
        assertInvalid(COURSE_TEXT + "cp 2 1 72 1 0 0 Again\n", "'cp 2' appears twice");
    }

    @Test
    void rejectsSectionsWithoutAFloorOrACheckpointWithoutATriggerBox() {
        assertInvalid(drop("floor 1 ", COURSE_TEXT), "section 1 has no 'floor' row");
        assertInvalid(drop("floor 0 ", COURSE_TEXT), "section 0 has no 'floor' row");
        assertInvalid(drop("cpz 2 ", COURSE_TEXT), "checkpoint 2 has no 'cpz' trigger box");
        assertInvalid(drop("cpz 1 ", COURSE_TEXT), "checkpoint 1 has no 'cpz' trigger box");
        assertEquals(1, ParkourCourse.parse(rows(drop("cpz 0 ", COURSE_TEXT))).checkpointCount(), "the start needs no trigger box");
    }

    @Test
    void rejectsRowsForCheckpointsOrSectionsThatDoNotExist() {
        assertInvalid(COURSE_TEXT + "floor 2 60\n", "'floor 2' does not belong to a section");
        assertInvalid(COURSE_TEXT + "cpz 3 0 0 0 1 1 1\n", "'cpz 3' does not belong to a checkpoint");
        assertInvalid(COURSE_TEXT + "path 2 1 70 1\n", "'path 2' does not belong to a section");
        assertInvalid(COURSE_TEXT + "path -1 1 70 1\n", "'path -1' does not belong to a section");
        assertInvalid(COURSE_TEXT + "floor 1 60\n", "'floor 1' appears twice");
        assertInvalid(COURSE_TEXT + "cpz 2 0 0 0 1 1 1\n", "'cpz 2' appears twice");
    }

    @Test
    void rejectsAFloorThatWouldRespawnRunnersBelowIt() {
        assertInvalid(COURSE_TEXT.replace("floor 0 66", "floor 0 70"), "floor 0 (70.0) must be below checkpoint 0");
        assertInvalid(COURSE_TEXT.replace("floor 1 68", "floor 1 73"), "floor 1 (73.0) must be below checkpoint 1");
    }

    @Test
    void rejectsMalformedRows() {
        assertInvalid(COURSE_TEXT.replace("cp 1 10.5", "cp 1 ten"), "Malformed 'cp' row");
        assertInvalid(COURSE_TEXT.replace("cp 1 10.5 72 0.5 90 0 Chapel Roof", "cp 1 10.5 72"), "Malformed 'cp' row");
        assertInvalid(COURSE_TEXT.replace("cpz 1 9 72 0 11 72 1", "cpz 1 9 72 0"), "Malformed 'cpz' row");
        assertInvalid(COURSE_TEXT.replace("floor 0 66", "floor 0 low"), "Malformed 'floor' row");
        assertInvalid(COURSE_TEXT.replace("path 1 15.5 72 0.5", "path 1 15.5 72"), "Malformed 'path' row");
        assertInvalid(COURSE_TEXT.replace("path 1 15.5 72 0.5", "path x 15.5 72 0.5"), "Malformed 'path' row");
    }

    @Test
    void guideLineFollowsThePathRowsInTheOrderTheyAreWritten() {
        ParkourCourse flipped = ParkourCourse.parse(rows(COURSE_TEXT
                .replace("path 1 15.5 72 0.5\npath 1 20.5 72 5.5", "path 1 20.5 72 5.5\npath 1 15.5 72 0.5")));
        assertGuides(flipped.nextGuides(at(12, 72, 0.5), 1), 20.5, 72, 5.5, 15.5, 72, 0.5);
        assertGuides(course().nextGuides(at(12, 72, 0.5), 1), 15.5, 72, 0.5, 20.5, 72, 5.5);
    }

    private static void assertGuides(List<Location> guides, double... coordinates) {
        assertEquals(coordinates.length / 3, guides.size(), guides.toString());
        for (int i = 0; i < guides.size(); i++) {
            Location guide = guides.get(i);
            assertEquals(coordinates[i * 3], guide.getX(), "guide " + i + " x");
            assertEquals(coordinates[i * 3 + 1], guide.getY(), "guide " + i + " y");
            assertEquals(coordinates[i * 3 + 2], guide.getZ(), "guide " + i + " z");
        }
    }

    private static void assertInvalid(String text, String message) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> ParkourCourse.parse(rows(text)));
        assertTrue(failure.getMessage().contains(message), failure.getMessage());
    }

    private static String drop(String prefix, String text) {
        return text.lines().filter(line -> !line.startsWith(prefix)).reduce("", (all, line) -> all + line + "\n");
    }

    private static String withoutRows(String text, String type) {
        return drop(type + " ", text);
    }

    private static Location at(double x, double y, double z) {
        return new Location(null, x, y, z);
    }

    /** Splits course text into rows the way {@link CourseData} does for rows without fixed fields. */
    private static Function<String, List<CourseData.Row>> rows(String text) {
        Map<String, List<CourseData.Row>> byType = new HashMap<>();
        for (String line : text.lines().skip(1).toList()) {
            if (line.isBlank()) continue;
            String[] head = line.split(" ", 2);
            String[] fields = head.length > 1 && !head[1].isEmpty() ? head[1].split(" ") : new String[0];
            byType.computeIfAbsent(head[0], type -> new ArrayList<>()).add(new CourseData.Row(head[0], fields, ""));
        }
        return type -> byType.getOrDefault(type, List.of());
    }
}
