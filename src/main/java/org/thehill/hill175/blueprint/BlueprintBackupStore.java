package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

public final class BlueprintBackupStore {
    /** The source that is the saved blueprint world; everything else is small journal state. */
    static final String CANONICAL = "canonical";

    /** Something that can fail with an IO error. */
    @FunctionalInterface
    interface Action {
        void run() throws IOException;
    }

    /** Lets the caller hold the journal folders still while they are copied. */
    @FunctionalInterface
    interface Guard {
        Guard NONE = Action::run;
        void around(Action copy) throws IOException;
    }

    private final Path folder;

    public BlueprintBackupStore(Path folder) throws IOException {
        this.folder = folder.toAbsolutePath().normalize();
        Files.createDirectories(this.folder);
    }

    public String capture(Map<String, Path> sources, String reason) throws IOException {
        return capture(sources, reason, Guard.NONE);
    }

    /**
     * Copies and checksums every source. The world is copied first without any hold; all other sources are copied
     * together inside {@code guard}, so they describe one moment. A failed capture leaves nothing behind.
     */
    String capture(Map<String, Path> sources, String reason, Guard guard) throws IOException {
        String id = Instant.now().toString().replace(':', '_') + "_" + UUID.randomUUID().toString().substring(0, 8);
        Path pending = BlueprintFiles.child(folder, id + ".partial");
        Files.createDirectory(pending);
        try {
            Properties manifest = new Properties();
            manifest.setProperty("createdAt", Instant.now().toString());
            manifest.setProperty("reason", reason);
            Map<String, Path> state = new LinkedHashMap<>(sources);
            Path world = state.remove(CANONICAL);
            if (world != null) captureSource(pending, CANONICAL, world, manifest);
            guard.around(() -> {
                for (var source : state.entrySet()) captureSource(pending, source.getKey(), source.getValue(), manifest);
            });
            BlueprintFiles.writeProperties(pending.resolve("manifest.properties"), manifest);
            BlueprintFiles.move(pending, BlueprintFiles.child(folder, id));
        } catch (IOException | RuntimeException exception) {
            try { deleteTree(pending); }
            catch (IOException cleanup) { exception.addSuppressed(cleanup); }
            throw exception;
        }
        verify(id);
        return id;
    }

    private void captureSource(Path pending, String name, Path source, Properties manifest) throws IOException {
        Path normalized = source.toAbsolutePath().normalize();
        if (normalized.startsWith(folder) || folder.startsWith(normalized) || Files.isSymbolicLink(source)) {
            throw new IOException("Unsafe blueprint backup source.");
        }
        Path target = BlueprintFiles.child(pending, name);
        if (Files.isDirectory(source)) BlueprintFiles.copyTree(source, target);
        else Files.copy(source, target);
        manifest.setProperty("source." + name, normalized.toString());
        try (var paths = Files.walk(target)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                String relative = pending.relativize(file).toString().replace('\\', '/');
                manifest.setProperty("sha256." + relative, BlueprintFiles.digest(file));
            }
        }
    }

    private static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (var paths = Files.walk(folder)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    public void verify(String id) throws IOException {
        Path backup = BlueprintFiles.child(folder, id);
        Properties manifest = BlueprintFiles.readProperties(backup.resolve("manifest.properties"));
        int count = 0;
        for (String name : manifest.stringPropertyNames()) {
            if (!name.startsWith("sha256.")) continue;
            count++;
            Path file = backup.resolve(name.substring(7)).normalize();
            if (!file.startsWith(backup) || Files.isSymbolicLink(file)
                    || !BlueprintFiles.digest(file).equals(manifest.getProperty(name))) {
                throw new IOException("Backup checksum mismatch: " + name);
            }
        }
        if (count == 0) throw new IOException("Blueprint backup contains no files.");
        try (var paths = Files.walk(backup)) {
            for (Path file : paths.toList()) {
                if (Files.isSymbolicLink(file)) throw new IOException("Symbolic link in backup.");
                if (!Files.isRegularFile(file)) continue;
                String relative = backup.relativize(file).toString().replace('\\', '/');
                if (!relative.equals("manifest.properties") && !manifest.containsKey("sha256." + relative)) {
                    throw new IOException("Unlisted backup file: " + relative);
                }
            }
        }
    }

    public List<String> list() throws IOException {
        try (var files = Files.list(folder)) {
            return files.filter(Files::isDirectory).filter(path -> !path.getFileName().toString().endsWith(".partial"))
                    .filter(path -> Files.isRegularFile(path.resolve("manifest.properties")))
                    .map(path -> path.getFileName().toString()).sorted(Comparator.reverseOrder()).toList();
        }
    }
}
