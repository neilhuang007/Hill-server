package org.thehill.hill175.minigames.leaderboard;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Each player's best Hill Grand Prix race and lap, kept in a small tab-separated file. Times are server ticks (20 a
 * second). Records belong to one track layout: when the layout changes the old file is set aside and the board starts
 * over, because times on a different circuit cannot be compared. Every recording call happens on the server thread;
 * the file is written on a background thread, coalescing bursts, the way the party registry is.
 */
public final class GrandPrixRecords implements AutoCloseable {
    private static final String MAGIC = "hill175-grand-prix-records";
    private static final String VERSION = "1";
    private static final int HEADER_FIELDS = 3;
    private static final int ROW_FIELDS = 4;
    private static final int MAX_FILE_NAME_PART = 60;
    private static final long COALESCE_MILLIS = 50L;

    /** One player's best times; a time of 0 means the player has none of that kind yet. */
    public record Entry(UUID player, String name, double raceTicks, double lapTicks) { }

    private record Stored(String name, double raceTicks, double lapTicks) {
        Entry entry(UUID player) {
            return new Entry(player, name, raceTicks, lapTicks);
        }
    }

    private final Path file;
    private final String courseId;
    private final Logger logger;
    private final Map<UUID, Stored> players = new LinkedHashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Object writeMonitor = new Object();
    private final Object stateLock = new Object();
    private String pending;
    private boolean writeScheduled;
    private boolean closed;
    private ScheduledThreadPoolExecutor writer;

    /** Loads the file when there is one. A missing, outdated or damaged file never throws; the records start empty. */
    public GrandPrixRecords(Path file, String courseId, Logger logger) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath();
        this.courseId = singleLine(Objects.requireNonNull(courseId, "courseId"));
        this.logger = Objects.requireNonNull(logger, "logger");
        load();
    }

    public void onChange(Runnable listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** Keeps the player's best (lowest) lap. */
    public void recordLap(UUID player, String name, double lapTicks) {
        if (update(player, name, 0.0, lapTicks)) notifyListeners();
    }

    /** Keeps the player's best (lowest) full race, and improves their best lap with the fastest lap of that race. */
    public void recordFinish(UUID player, String name, double raceTicks, double bestLapTicks) {
        if (update(player, name, raceTicks, bestLapTicks)) notifyListeners();
    }

    /** Players with a finished race, fastest first. */
    public synchronized List<Entry> topRaces(int limit) {
        return players.entrySet().stream()
                .filter(stored -> stored.getValue().raceTicks() > 0.0)
                .map(stored -> stored.getValue().entry(stored.getKey()))
                .sorted(Comparator.comparingDouble(Entry::raceTicks).thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Entry::player))
                .limit(Math.max(0, limit))
                .toList();
    }

    public synchronized Optional<Entry> fastestLap() {
        return players.entrySet().stream()
                .filter(stored -> stored.getValue().lapTicks() > 0.0)
                .map(stored -> stored.getValue().entry(stored.getKey()))
                .min(Comparator.comparingDouble(Entry::lapTicks).thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Entry::player));
    }

    /** Writes anything still queued, on the calling thread. Later changes are then written at once. */
    @Override
    public void close() {
        synchronized (stateLock) {
            closed = true;
        }
        try {
            writePending();
        } finally {
            synchronized (stateLock) {
                if (writer != null) {
                    writer.shutdownNow();
                    writer = null;
                }
            }
        }
    }

    private synchronized boolean update(UUID player, String name, double raceTicks, double lapTicks) {
        double race = isTime(raceTicks) ? raceTicks : 0.0;
        double lap = isTime(lapTicks) ? lapTicks : 0.0;
        if (player == null || (race == 0.0 && lap == 0.0)) return false;
        String latestName = LeaderboardText.displayName(name);
        Stored current = players.get(player);
        Stored next = current == null ? new Stored(latestName, race, lap)
                : new Stored(latestName, better(current.raceTicks(), race), better(current.lapTicks(), lap));
        if (next.equals(current)) return false;
        players.put(player, next);
        saveAsync(serialize());
        return true;
    }

    private static boolean isTime(double ticks) {
        return Double.isFinite(ticks) && ticks > 0.0;
    }

    /** The lower of two times, where 0 means no time at all. */
    private static double better(double stored, double candidate) {
        if (candidate <= 0.0) return stored;
        return stored <= 0.0 || candidate < stored ? candidate : stored;
    }

    private void notifyListeners() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException failure) {
                logger.log(Level.WARNING, "A Grand Prix leaderboard listener failed.", failure);
            }
        }
    }

    private String serialize() {
        StringBuilder text = new StringBuilder(MAGIC).append('\t').append(VERSION).append('\t').append(courseId).append('\n');
        players.forEach((id, stored) -> text.append(id).append('\t').append(stored.name()).append('\t')
                .append(stored.raceTicks()).append('\t').append(stored.lapTicks()).append('\n'));
        return text.toString();
    }

    private void load() {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("It is not a regular file.");
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            String[] header = lines.isEmpty() ? new String[0] : lines.getFirst().split("\t", -1);
            if (header.length < HEADER_FIELDS || !MAGIC.equals(header[0]) || !VERSION.equals(header[1])) {
                throw new IOException("It is not a version " + VERSION + " Grand Prix records file.");
            }
            if (!courseId.equals(header[2])) {
                moveAside(header[2]);
                return;
            }
            players.putAll(parseRows(lines));
        } catch (IOException | RuntimeException failure) {
            players.clear();
            keepBadCopy(failure);
        }
    }

    private static Map<UUID, Stored> parseRows(List<String> lines) {
        Map<UUID, Stored> loaded = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length != ROW_FIELDS) throw new IllegalArgumentException("A record needs " + ROW_FIELDS + " fields.");
            double race = Double.parseDouble(fields[2]);
            double lap = Double.parseDouble(fields[3]);
            if (!Double.isFinite(race) || race < 0.0 || !Double.isFinite(lap) || lap < 0.0) {
                throw new IllegalArgumentException("A record holds an impossible time.");
            }
            loaded.put(UUID.fromString(fields[0]), new Stored(LeaderboardText.displayName(fields[1]), race, lap));
        }
        return loaded;
    }

    /** The track changed since these records were written, so they are kept for reference but no longer count. */
    private void moveAside(String oldCourseId) {
        String label = fileNamePart(oldCourseId);
        String base = file.getFileName().toString();
        Path target = file.resolveSibling(label.isEmpty() ? base + ".old" : base + "." + label + ".old");
        try {
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
            logger.info("The Grand Prix track changed (" + oldCourseId + " -> " + courseId + "); the old records were moved to "
                    + target.getFileName() + ".");
        } catch (IOException failure) {
            logger.warning("The Grand Prix track changed but the old records could not be moved aside: " + failure);
        }
    }

    private void keepBadCopy(Exception failure) {
        Path copy = file.resolveSibling(file.getFileName() + ".bad");
        logger.warning("The Grand Prix records in " + file + " are unreadable (" + failure.getMessage()
                + "); starting empty and keeping a copy as " + copy.getFileName() + ".");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException copyFailure) {
            logger.warning("Could not keep a copy of the unreadable Grand Prix records: " + copyFailure);
        }
    }

    private static String fileNamePart(String text) {
        String safe = text.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^[._]+|_+$", "");
        return safe.length() > MAX_FILE_NAME_PART ? safe.substring(0, MAX_FILE_NAME_PART) : safe;
    }

    private static String singleLine(String text) {
        return text.replaceAll("[\\x00-\\x1F\\x7F-\\x9F]+", " ").strip();
    }

    /** Queues a snapshot and returns at once; a snapshot queued while another waits replaces it. */
    private void saveAsync(String snapshot) {
        boolean writeNow;
        synchronized (stateLock) {
            pending = snapshot;
            writeNow = closed;
            if (!closed && !writeScheduled) {
                writeScheduled = true;
                writer().schedule(this::runScheduledWrite, COALESCE_MILLIS, TimeUnit.MILLISECONDS);
            }
        }
        if (writeNow) writePending();
    }

    private ScheduledThreadPoolExecutor writer() {
        if (writer == null) {
            writer = new ScheduledThreadPoolExecutor(1, job -> {
                Thread thread = new Thread(job, "hill175-grand-prix-writer");
                thread.setDaemon(true);
                return thread;
            });
            writer.setKeepAliveTime(30L, TimeUnit.SECONDS);
            writer.allowCoreThreadTimeOut(true);
        }
        return writer;
    }

    private void runScheduledWrite() {
        synchronized (stateLock) {
            writeScheduled = false;
        }
        writePending();
    }

    private void writePending() {
        synchronized (writeMonitor) {
            while (true) {
                String next;
                synchronized (stateLock) {
                    next = pending;
                    pending = null;
                }
                if (next == null) return;
                write(next);
            }
        }
    }

    private void write(String snapshot) {
        try {
            save(snapshot);
        } catch (IOException | RuntimeException failure) {
            logger.warning("Could not save the Grand Prix records to " + file + ": " + failure);
        }
    }

    /** Writes a temporary file beside the records and swaps it in, so a crash never leaves half a file. */
    private void save(String contents) throws IOException {
        Path folder = file.getParent();
        Files.createDirectories(folder);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The records file must be a regular file.");
        }
        Path temporary = Files.createTempFile(folder, "grand-prix-records-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(contents.getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            replaceFile(temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void replaceFile(Path temporary) throws IOException {
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicFailure) {
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackFailure) {
                fallbackFailure.addSuppressed(atomicFailure);
                throw fallbackFailure;
            }
        }
    }
}
