package org.thehill.hill175.world;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Blocking world-folder operations. Callers run them on the world IO thread, never on the server thread. */
final class WorldFolders {
    private WorldFolders() {
    }

    /**
     * Copies a folder tree, skipping paths the filter rejects. The copy stops with a
     * {@link CancellationException} between files once the supplier reports cancellation.
     */
    static void copyTree(Path source, Path target, Predicate<Path> skip, BooleanSupplier cancelled) throws IOException {
        try (var paths = Files.walk(source)) {
            for (Path sourcePath : (Iterable<Path>) paths::iterator) {
                if (cancelled.getAsBoolean()) {
                    throw new CancellationException("The copy of " + source + " was abandoned.");
                }
                Path relative = source.relativize(sourcePath);
                if (skip.test(relative)) {
                    continue;
                }
                Path targetPath = target.resolve(relative);
                if (Files.isDirectory(sourcePath)) {
                    Files.createDirectories(targetPath);
                    continue;
                }
                Files.createDirectories(targetPath.getParent());
                Files.copy(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Deletes a folder tree; returns true when nothing is left at the path. */
    static boolean deleteTree(Path target) throws IOException {
        if (!Files.exists(target)) {
            return true;
        }
        try (var paths = Files.walk(target)) {
            for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(path);
            }
        }
        return !Files.exists(target);
    }

    /** Moves a finished folder into place, atomically where the filesystem allows it. */
    static void moveIntoPlace(Path staged, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        try {
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(staged, destination);
        }
    }
}
