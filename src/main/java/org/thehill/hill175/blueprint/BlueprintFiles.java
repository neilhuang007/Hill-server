package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;

final class BlueprintFiles {
    private BlueprintFiles() { }

    /** A source file was written while it was being copied. The source is fine; the copy must be made again. */
    static final class ChangedWhileCopying extends IOException {
        ChangedWhileCopying(String message) { super(message); }
    }

    static void atomicWrite(Path destination, byte[] bytes) throws IOException {
        Files.createDirectories(destination.getParent());
        Path temporary = destination.resolveSibling(destination.getFileName() + ".tmp." + UUID.randomUUID());
        try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        move(temporary, destination);
    }

    static void move(Path source, Path destination) throws IOException {
        try { Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static Properties readProperties(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Symbolic link metadata is not accepted: " + file);
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) { properties.load(reader); }
        return properties;
    }

    static void writeProperties(Path file, Properties properties) throws IOException {
        var text = new java.io.StringWriter();
        properties.store(text, "Hill campus blueprint");
        atomicWrite(file, text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Remembers each file's size and modification time as it is copied, so a copy made while something else may
     * still write the source (a background copy of a world) is rejected instead of silently keeping a torn file.
     */
    static final class Stamps {
        private final java.util.Map<Path, String> seen = new java.util.LinkedHashMap<>();

        void record(Path file) throws IOException { seen.put(file, stamp(file)); }

        void verifyUnchanged() throws IOException {
            for (var entry : seen.entrySet()) {
                if (!entry.getValue().equals(stamp(entry.getKey()))) {
                    throw new ChangedWhileCopying("A file changed while it was being copied, so the copy was discarded: " + entry.getKey());
                }
            }
        }

        private static String stamp(Path file) throws IOException {
            var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
            return attributes.size() + ":" + attributes.lastModifiedTime().toMillis();
        }
    }

    static void copyTree(Path source, Path destination) throws IOException {
        Stamps stamps = new Stamps();
        copyTree(source, destination, stamps);
        stamps.verifyUnchanged();
    }

    static void copyTree(Path source, Path destination, Stamps stamps) throws IOException {
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing source folder: " + source);
        if (Files.exists(destination)) throw new IOException("Destination already exists: " + destination);
        try (var paths = Files.walk(source)) {
            for (Path file : paths.toList()) copyPath(source, destination, file, stamps);
        }
    }

    private static void copyPath(Path source, Path destination, Path file, Stamps stamps) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Symbolic links are not accepted in snapshots: " + file);
        Path target = destination.resolve(source.relativize(file));
        if (Files.isDirectory(file)) { Files.createDirectories(target); return; }
        if (file.getFileName().toString().equals("session.lock")) return;
        stamps.record(file);
        Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
    }

    static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    static String digest(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Symbolic link snapshot is not accepted: " + file);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    static Path child(Path root, String name) {
        if (name == null || !name.matches("[A-Za-z0-9_.-]+") || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("Invalid snapshot name.");
        }
        Path child = root.resolve(name).toAbsolutePath().normalize();
        if (!child.getParent().equals(root.toAbsolutePath().normalize())) throw new IllegalArgumentException("Invalid path.");
        return child;
    }
}
