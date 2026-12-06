package org.thehill.hill175.world;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorldFoldersTest {
    private static Path write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    @Test
    void copiesTheTreeAndSkipsRejectedPaths(@TempDir Path root) throws IOException {
        Path source = root.resolve("source");
        write(source.resolve("region").resolve("r.0.0.mca"), "region");
        write(source.resolve("level.dat"), "identity");
        write(source.resolve("data").resolve("note.txt"), "note");

        WorldFolders.copyTree(source, root.resolve("target"), relative -> relative.getFileName().toString().equals("level.dat"),
                () -> false);

        assertEquals("region", Files.readString(root.resolve("target/region/r.0.0.mca")));
        assertEquals("note", Files.readString(root.resolve("target/data/note.txt")));
        assertFalse(Files.exists(root.resolve("target/level.dat")));
    }

    @Test
    void stopsCopyingOnceCancelled(@TempDir Path root) throws IOException {
        Path source = root.resolve("source");
        write(source.resolve("a.txt"), "a");
        write(source.resolve("b.txt"), "b");
        write(source.resolve("c.txt"), "c");
        AtomicInteger checks = new AtomicInteger();

        assertThrows(CancellationException.class, () ->
                WorldFolders.copyTree(source, root.resolve("target"), relative -> false, () -> checks.incrementAndGet() > 2));

        long copied;
        try (var files = Files.walk(root.resolve("target"))) {
            copied = files.filter(Files::isRegularFile).count();
        }
        assertTrue(copied < 3, "the copy stopped between files");
    }

    @Test
    void deletesATreeAndReportsAnAbsentOneAsGone(@TempDir Path root) throws IOException {
        Path folder = root.resolve("world");
        write(folder.resolve("region").resolve("r.0.0.mca"), "x");
        write(folder.resolve("level.dat"), "y");

        assertTrue(WorldFolders.deleteTree(folder));
        assertFalse(Files.exists(folder));
        assertTrue(WorldFolders.deleteTree(folder), "nothing left is also success");
    }

    @Test
    void movesAFinishedFolderIntoPlaceCreatingItsParents(@TempDir Path root) throws IOException {
        Path staged = root.resolve("hill_people_a_copying");
        write(staged.resolve("region").resolve("r.0.0.mca"), "world");
        Path destination = root.resolve("world").resolve("dimensions").resolve("minecraft").resolve("hill_people_a");

        WorldFolders.moveIntoPlace(staged, destination);

        assertEquals("world", Files.readString(destination.resolve("region/r.0.0.mca")));
        assertFalse(Files.exists(staged), "the staging folder is gone once moved");
    }
}
