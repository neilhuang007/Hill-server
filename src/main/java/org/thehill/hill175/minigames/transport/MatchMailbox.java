package org.thehill.hill175.minigames.transport;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Properties;
import java.util.UUID;

/** The hub and arena share only this private directory, never playerdata or world saves. */
final class MatchMailbox {
    private final Path directory;
    private final Path heartbeat;
    private final Path roster;

    MatchMailbox(Path directory) {
        this.directory = directory;
        heartbeat = directory.resolve("backend.ready");
        roster = directory.resolve("match.properties");
    }

    static MatchMailbox configured() {
        String path = System.getenv("HILL175_MINIGAMES_DIR");
        if (path == null || path.isBlank()) throw new IllegalStateException("Missing HILL175_MINIGAMES_DIR");
        return new MatchMailbox(Path.of(path));
    }

    UUID liveBackend(long now) throws IOException {
        try {
            long age = now - Files.getLastModifiedTime(heartbeat).toMillis();
            return age < 0 || age > 10000 ? null : UUID.fromString(Files.readString(heartbeat).trim());
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    boolean occupied() {
        return Files.exists(roster);
    }

    void begin(UUID boot) throws IOException {
        Files.deleteIfExists(heartbeat);
        clearMatch();
        Path temporary = Files.createTempFile(directory, ".backend", ".tmp");
        try {
            Files.writeString(temporary, boot.toString());
            Files.move(temporary, heartbeat, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void pulse(long now) throws IOException {
        Files.setLastModifiedTime(heartbeat, FileTime.fromMillis(now));
    }

    boolean publish(MatchRoster match) throws IOException {
        Path temporary = Files.createTempFile(directory, ".match", ".tmp");
        try {
            try (var out = Files.newOutputStream(temporary)) {
                match.encode().store(out, null);
            }
            // A hard link publishes a complete file and fails atomically if another match owns the slot.
            Files.createLink(roster, temporary);
            return true;
        } catch (FileAlreadyExistsException busy) {
            return false;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    MatchRoster read() throws IOException {
        try (var in = Files.newInputStream(roster)) {
            Properties data = new Properties();
            data.load(in);
            return MatchRoster.decode(data);
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    void clearMatch() throws IOException {
        Files.deleteIfExists(roster);
    }

    void stop() throws IOException {
        Files.deleteIfExists(heartbeat);
        clearMatch();
    }
}
