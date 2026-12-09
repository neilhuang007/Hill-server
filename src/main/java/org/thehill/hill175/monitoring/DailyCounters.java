package org.thehill.hill175.monitoring;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Stores two anonymous counters per observed UTC day. One writer owns each file. */
public final class DailyCounters implements AutoCloseable {
    private static final int RETENTION_DAYS = 90;
    private static final int MAX_FILE_BYTES = 8192;
    private static final String MAGIC = "hill175-daily-counters";
    private static final String VERSION = "2";
    private static final Counts ZERO = new Counts(0, 0);

    public record Counts(long first, long second) {}

    public record Snapshot(Instant updatedAt, Map<LocalDate, Counts> days, long secondBeforeRetention) {
        public Snapshot {
            Objects.requireNonNull(updatedAt, "updatedAt");
            if (secondBeforeRetention < 0) throw new IllegalArgumentException("Negative second-counter baseline");
            days = Collections.unmodifiableMap(new TreeMap<>(days));
        }

        /** Running sum of the second counter, only for days actually observed. */
        public Map<LocalDate, Long> cumulativeSecondCounts() {
            Map<LocalDate, Long> totals = new TreeMap<>();
            long total = secondBeforeRetention;
            for (var entry : days.entrySet()) {
                total = add(total, entry.getValue().second());
                totals.put(entry.getKey(), total);
            }
            return Collections.unmodifiableMap(totals);
        }
    }

    private final Path file;
    private final Logger logger;
    private final TreeMap<LocalDate, Counts> days;
    private final ScheduledThreadPoolExecutor writer;
    private Instant updatedAt;
    private long secondBeforeRetention;
    private boolean closed;

    public DailyCounters(Path file, Logger logger) throws IOException {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        this.logger = Objects.requireNonNull(logger, "logger");
        if (this.file.getParent() == null) {
            throw new IOException("Daily counter file must have a parent directory: " + this.file);
        }
        days = new TreeMap<>();
        try {
            Snapshot previous = read(this.file);
            days.putAll(previous.days());
            secondBeforeRetention = previous.secondBeforeRetention();
        } catch (NoSuchFileException missing) {
            // No previous observations to carry forward.
        }
        Instant now = Instant.now();
        if (!days.isEmpty() && days.lastKey().isAfter(utcDay(now))) {
            throw new IOException("Daily counter file has a day in the future: " + this.file);
        }
        observe(now);
        writer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "hill175-daily-counters");
            thread.setDaemon(true);
            return thread;
        });
        writer.scheduleWithFixedDelay(this::checkpoint, 0, 1, TimeUnit.MINUTES);
    }

    public synchronized void increment(long first, long second) {
        if (first < 0 || second < 0) {
            throw new IllegalArgumentException("Daily counter increments must be non-negative");
        }
        if (closed) return;
        LocalDate day = observe(Instant.now());
        Counts previous = days.get(day);
        days.put(day, new Counts(add(previous.first(), first), add(previous.second(), second)));
    }

    public synchronized Snapshot snapshot() {
        if (!closed) observe(Instant.now());
        return new Snapshot(updatedAt, days, secondBeforeRetention);
    }

    /** Reads an atomic checkpoint, without adding any coverage on behalf of its writer. */
    public static Snapshot read(Path file) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw invalid(file, "file exceeds size limit");
        }
        String[] lines;
        try {
            lines = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().split("\n", -1);
        } catch (CharacterCodingException ex) {
            throw new IOException("Invalid daily counter file " + file + ": expected UTF-8", ex);
        }
        String[] header = lines[0].split("\t", -1);
        boolean legacy = header.length == 4 && "1".equals(header[1]);
        boolean current = header.length == 5 && VERSION.equals(header[1]);
        if (!MAGIC.equals(header[0]) || (!legacy && !current)) {
            throw invalid(file, "unsupported header or version");
        }
        try {
            // V1 cannot recover counts pruned before this snapshot was written.
            long baseline = legacy ? 0 : Long.parseLong(header[4]);
            if (baseline < 0) throw invalid(file, "negative second-counter baseline");
            Instant at = Instant.parse(header[2]);
            long lastDay = utcDay(at).toEpochDay();
            int size = Integer.parseInt(header[3]);
            if (size < 1 || size > RETENTION_DAYS || lines.length != size + 2 || !lines[size + 1].isEmpty()) {
                throw invalid(file, "invalid bucket count or missing newline");
            }
            Map<LocalDate, Counts> values = new TreeMap<>();
            long previousDay = lastDay - RETENTION_DAYS;
            for (int index = 1; index <= size; index++) {
                String[] row = lines[index].split("\t", -1);
                if (row.length != 3) {
                    throw invalid(file, "invalid bucket at line " + (index + 1));
                }
                LocalDate date = LocalDate.parse(row[0]);
                long day = date.toEpochDay();
                long first = Long.parseLong(row[1]);
                long second = Long.parseLong(row[2]);
                if (day <= previousDay || day > lastDay || first < 0 || second < 0) {
                    throw invalid(file, "invalid bucket at line " + (index + 1));
                }
                values.put(date, new Counts(first, second));
                previousDay = day;
            }
            if (previousDay != lastDay) {
                throw invalid(file, "missing checkpoint-day bucket");
            }
            return new Snapshot(at, values, baseline);
        } catch (DateTimeException | NumberFormatException ex) {
            throw new IOException("Invalid daily counter file " + file + ": malformed date or number", ex);
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            Snapshot latest = snapshot();
            closed = true;
            writer.execute(() -> writeSafely(latest));
            writer.shutdown();
        }
        try {
            if (writer.awaitTermination(2, TimeUnit.SECONDS)) return;
            logger.warning("Timed out flushing daily counters to " + file);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            logger.warning("Interrupted while flushing daily counters to " + file);
        }
        writer.shutdownNow();
    }

    private LocalDate observe(Instant now) {
        LocalDate day = utcDay(now);
        if (updatedAt != null && !days.isEmpty() && day.isBefore(days.lastKey())) {
            return days.lastKey();
        }
        updatedAt = now;
        var expired = days.headMap(day.minusDays(RETENTION_DAYS - 1L), false);
        for (Counts counts : expired.values()) {
            secondBeforeRetention = add(secondBeforeRetention, counts.second());
        }
        expired.clear();
        days.putIfAbsent(day, ZERO);
        return day;
    }

    private void checkpoint() {
        Snapshot latest;
        synchronized (this) {
            if (closed) return;
            latest = snapshot();
        }
        writeSafely(latest);
    }

    private void writeSafely(Snapshot latest) {
        try {
            write(latest);
        } catch (IOException | SecurityException ex) {
            logger.log(Level.WARNING, "Could not checkpoint daily counters to " + file, ex);
        }
    }

    private void write(Snapshot latest) throws IOException {
        StringBuilder contents = new StringBuilder(MAGIC).append('\t').append(VERSION).append('\t')
                .append(latest.updatedAt()).append('\t').append(latest.days().size()).append('\t')
                .append(latest.secondBeforeRetention()).append('\n');
        latest.days().forEach((day, counts) -> contents.append(day).append('\t').append(counts.first())
                .append('\t').append(counts.second()).append('\n'));
        Path parent = file.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".daily-counters-", ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(contents.toString().getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static LocalDate utcDay(Instant instant) {
        return LocalDate.ofInstant(instant, ZoneOffset.UTC);
    }

    private static long add(long count, long increment) {
        return increment > Long.MAX_VALUE - count ? Long.MAX_VALUE : count + increment;
    }

    private static IOException invalid(Path file, String explanation) {
        return new IOException("Invalid daily counter file " + file + ": " + explanation);
    }
}
