package org.thehill.hill175.blueprint;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Student requests and staff updates. The summary list and the decoded requests live in memory and change first;
 * the files are written on one background thread in the order they were requested, so the server thread never
 * waits for a disk sync or a checksum.
 */
public final class BlueprintRepository {
    static final int MAXIMUM_CHANGES = 65_536;
    private static final int FORMAT = 0x48425031;
    private static final int MAXIMUM_STRUCTURE_BYTES = 1_048_576;
    private static final long MAXIMUM_CHANGE_BYTES = 268_435_456L;
    /** Decoded requests kept for the next reader; a large request that falls out is read again when needed. */
    private static final long MAXIMUM_CACHE_BYTES = 64L * 1024 * 1024;
    private final Path folder;
    private final ExecutorService ordered;
    private final Map<UUID, Submission> loaded = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<UUID, Long> weights = new HashMap<>();
    private final Set<UUID> pinned = new HashSet<>();
    private long loadedBytes;
    private volatile List<Summary> summaries = List.of();
    private IOException cacheFailure;

    public enum Status { PENDING, APPROVED, REJECTED, WITHDRAWN }

    public record Summary(UUID id, UUID entryId, String author, String title, String baseRevision,
                          Instant createdAt, Status status, String reviewer, String reason, int changedBlocks) {
        public Summary {
            java.util.Objects.requireNonNull(id);
            java.util.Objects.requireNonNull(entryId);
            java.util.Objects.requireNonNull(createdAt);
            java.util.Objects.requireNonNull(status);
            java.util.Objects.requireNonNull(reviewer);
            java.util.Objects.requireNonNull(reason);
            if (author == null || author.isBlank() || title == null || title.isBlank() || baseRevision == null || baseRevision.isBlank()
                    || changedBlocks < 1 || changedBlocks > MAXIMUM_CHANGES) throw new IllegalArgumentException("Invalid proposal summary metadata.");
        }
    }

    public record Submission(UUID id, UUID entryId, String author, String title, String baseRevision,
                             Instant createdAt, Status status, String reviewer, String reason, List<BlockChange> changes) {
        public Submission {
            java.util.Objects.requireNonNull(id);
            java.util.Objects.requireNonNull(entryId);
            java.util.Objects.requireNonNull(createdAt);
            java.util.Objects.requireNonNull(status);
            java.util.Objects.requireNonNull(reviewer);
            java.util.Objects.requireNonNull(reason);
            if (author == null || author.isBlank() || title == null || title.isBlank() || baseRevision == null || baseRevision.isBlank()) {
                throw new IllegalArgumentException("Submission author, title and baseline revision are required.");
            }
            changes = List.copyOf(changes);
        }
        public Submission decide(Status decision, String actor, String detail) {
            if (status != Status.PENDING || decision == Status.PENDING) throw new IllegalStateException("Submission is already decided.");
            return new Submission(id, entryId, author, title, baseRevision, createdAt, decision, actor, detail, changes);
        }
    }

    public BlueprintRepository(Path folder) throws IOException {
        this.folder = folder;
        Files.createDirectories(folder);
        ordered = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "Hill175-Blueprint-Submissions");
            thread.setDaemon(true);
            return thread;
        });
        try { loadSummaries(); }
        catch (IOException exception) { cacheFailure = exception; }
    }

    public List<Summary> summaries() throws IOException { requireCache(); return summaries; }

    private void requireCache() throws IOException {
        if (cacheFailure != null) throw new IOException("Blueprint repository cache could not be initialized safely. Restart after resolving the saved data error.", cacheFailure);
    }

    public boolean exists(UUID id) {
        synchronized (this) { if (loaded.containsKey(id)) return true; }
        return Files.isDirectory(folder.resolve(id.toString()));
    }

    // ---------------------------------------------------------------- memory first, disk in order

    /** A request that is already in memory, or null. Never touches the disk, so the server thread may call it. */
    public Submission cached(UUID id) {
        synchronized (this) { return loaded.get(id); }
    }

    /** Decodes a request on the given executor (a worker thread) and keeps it in memory for the next reader. */
    public CompletableFuture<Submission> load(UUID id, Executor executor) {
        Submission cached = cached(id);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return CompletableFuture.supplyAsync(() -> {
            try { return read(id); }
            catch (IOException exception) { throw new CompletionException(exception); }
        }, executor);
    }

    /** Records a new waiting request. The returned future completes when it is safely on disk. */
    public CompletableFuture<Void> createLater(Submission submission) {
        try {
            requireCache();
            if (submission.status() != Status.PENDING || submission.changes().isEmpty()) throw new IllegalArgumentException("Invalid proposal.");
            synchronized (this) {
                if (loaded.containsKey(submission.id()) || summaries.stream().anyMatch(summary -> summary.id().equals(submission.id()))) {
                    throw new IOException("Submission already exists.");
                }
                remember(submission, true);
                commit(summarize(submission));
            }
        } catch (IOException | RuntimeException exception) { return CompletableFuture.failedFuture(exception); }
        return CompletableFuture.runAsync(() -> {
            try { writeNew(submission); }
            catch (IOException exception) { throw new CompletionException(exception); }
        }, ordered).whenComplete((ignored, error) -> {
            synchronized (this) {
                pinned.remove(submission.id());
                if (error != null) discard(submission.id());
                else trim();
            }
        });
    }

    /**
     * Decides a waiting request. The decision is visible in memory at once; the returned future completes when it is
     * on disk. If the disk write fails the request goes back to waiting.
     */
    public CompletableFuture<Submission> decideLater(UUID id, Status status, String actor, String reason) {
        Summary before;
        Submission known;
        try {
            requireCache();
            synchronized (this) {
                before = summaries.stream().filter(summary -> summary.id().equals(id)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("That request no longer exists."));
                if (before.status() != Status.PENDING || status == Status.PENDING) throw new IllegalStateException("Submission is already decided.");
                known = loaded.get(id);
                commit(new Summary(before.id(), before.entryId(), before.author(), before.title(), before.baseRevision(), before.createdAt(),
                        status, actor, reason, before.changedBlocks()));
                if (known != null) remember(known.decide(status, actor, reason), pinned.contains(id));
            }
        } catch (IOException | RuntimeException exception) { return CompletableFuture.failedFuture(exception); }
        Submission waiting = known;
        return CompletableFuture.supplyAsync(() -> {
            try {
                Submission original = waiting != null ? waiting : readFromDisk(id);
                Submission decided = original.decide(status, actor, reason);
                writeDecision(decided);
                synchronized (this) { remember(decided, false); }
                return decided;
            } catch (IOException exception) { throw new CompletionException(exception); }
        }, ordered).whenComplete((decided, error) -> {
            if (error == null) return;
            synchronized (this) {
                commit(before);
                loaded.remove(id);
                weights.remove(id);
            }
        });
    }

    /** Runs the action on the writer thread, after every earlier write, while no later write can start. */
    void exclusive(BlueprintBackupStore.Action action) throws IOException {
        try {
            CompletableFuture.runAsync(() -> {
                try { action.run(); }
                catch (IOException exception) { throw new CompletionException(exception); }
            }, ordered).join();
        } catch (CompletionException exception) {
            if (exception.getCause() instanceof IOException io) throw io;
            throw exception;
        }
    }

    /** Waits for every queued write, then stops the writer thread. */
    public void close() {
        ordered.shutdown();
        try { ordered.awaitTermination(30, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    // ---------------------------------------------------------------- blocking forms, for worker threads and tests

    public void create(Submission submission) throws IOException { await(createLater(submission)); }

    public void saveDecision(Submission submission) throws IOException {
        if (submission.status() == Status.PENDING) throw new IllegalStateException("Invalid submission decision.");
        Summary current;
        synchronized (this) {
            current = summaries.stream().filter(summary -> summary.id().equals(submission.id())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Invalid submission decision."));
        }
        if (!current.entryId().equals(submission.entryId()) || !current.author().equals(submission.author())
                || !current.title().equals(submission.title()) || !current.baseRevision().equals(submission.baseRevision())
                || !current.createdAt().equals(submission.createdAt()) || current.changedBlocks() != submission.changes().size()) {
            throw new IllegalStateException("Invalid submission decision.");
        }
        await(decideLater(submission.id(), submission.status(), submission.reviewer(), submission.reason()));
    }

    private static <T> T await(CompletableFuture<T> future) throws IOException {
        try { return future.join(); }
        catch (CompletionException exception) {
            if (exception.getCause() instanceof IOException io) throw io;
            if (exception.getCause() instanceof RuntimeException runtime) throw runtime;
            throw exception;
        }
    }

    public Submission read(UUID id) throws IOException {
        requireCache();
        Submission cached = cached(id);
        if (cached != null) return cached;
        Submission disk = readFromDisk(id);
        synchronized (this) {
            Submission newer = loaded.get(id);
            if (newer != null) return newer;
            remember(disk, false);
        }
        return disk;
    }

    public List<Submission> list() throws IOException {
        List<Submission> result = new ArrayList<>();
        for (Summary summary : summaries()) result.add(read(summary.id()));
        return List.copyOf(result);
    }

    // ---------------------------------------------------------------- disk

    private void writeNew(Submission submission) throws IOException {
        Path target = folder.resolve(submission.id().toString());
        if (Files.exists(target)) throw new IOException("Submission already exists.");
        Path staged = folder.resolve(submission.id() + ".partial");
        Files.createDirectory(staged);
        BlueprintFiles.atomicWrite(staged.resolve("changes.bin"), encode(submission.changes()));
        saveMetadata(submission, staged);
        BlueprintFiles.move(staged, target);
    }

    private void writeDecision(Submission submission) throws IOException {
        saveMetadata(submission, folder.resolve(submission.id().toString()));
    }

    private void saveMetadata(Submission submission, Path target) throws IOException {
        Properties values = new Properties();
        values.setProperty("id", submission.id().toString());
        values.setProperty("entry", submission.entryId().toString());
        values.setProperty("author", submission.author());
        values.setProperty("title", submission.title());
        values.setProperty("baseRevision", submission.baseRevision());
        values.setProperty("createdAt", submission.createdAt().toString());
        values.setProperty("status", submission.status().name());
        values.setProperty("reviewer", submission.reviewer());
        values.setProperty("reason", submission.reason());
        values.setProperty("changedBlocks", Integer.toString(submission.changes().size()));
        values.setProperty("changesSha256", BlueprintFiles.digest(target.resolve("changes.bin")));
        BlueprintFiles.writeProperties(target.resolve("submission.properties"), values);
    }

    private Submission readFromDisk(UUID id) throws IOException {
        Path target = folder.resolve(id.toString());
        Properties values = BlueprintFiles.readProperties(target.resolve("submission.properties"));
        if (!id.toString().equals(values.getProperty("id"))) throw new IOException("Submission identity mismatch.");
        if (Files.size(target.resolve("changes.bin")) > MAXIMUM_CHANGE_BYTES
                || !BlueprintFiles.digest(target.resolve("changes.bin")).equals(values.getProperty("changesSha256"))) {
            throw new IOException("Submission snapshot size or checksum mismatch.");
        }
        try {
            List<BlockChange> changes = decode(Files.readAllBytes(target.resolve("changes.bin")));
            if (changes.isEmpty()) throw new IOException("Submission has no changes.");
            if (Integer.parseInt(values.getProperty("changedBlocks", Integer.toString(changes.size()))) != changes.size()) {
                throw new IOException("Submission changed-block count mismatch.");
            }
            return new Submission(id, UUID.fromString(values.getProperty("entry")), values.getProperty("author"),
                    values.getProperty("title"), values.getProperty("baseRevision"), Instant.parse(values.getProperty("createdAt")),
                    Status.valueOf(values.getProperty("status")), values.getProperty("reviewer"), values.getProperty("reason"), changes);
        } catch (RuntimeException exception) { throw new IOException("Invalid submission metadata: " + id, exception); }
    }

    private void loadSummaries() throws IOException {
        List<Summary> found = new ArrayList<>();
        try (var entries = Files.list(folder)) {
            for (Path entry : entries.filter(Files::isDirectory).toList()) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".partial")) continue;
                try { found.add(summarize(readFromDisk(UUID.fromString(name)))); }
                catch (IllegalArgumentException exception) { throw new IOException("Invalid submission directory: " + name, exception); }
            }
        }
        found.sort(Comparator.comparing(Summary::createdAt).reversed());
        summaries = List.copyOf(found);
    }

    // ---------------------------------------------------------------- memory

    /** Replaces or adds a summary, newest first. Call while holding the repository lock. */
    private void commit(Summary summary) {
        List<Summary> updated = new ArrayList<>(summaries);
        updated.removeIf(existing -> existing.id().equals(summary.id()));
        updated.add(summary);
        updated.sort(Comparator.comparing(Summary::createdAt).reversed());
        summaries = List.copyOf(updated);
    }

    /** Keeps a decoded request in memory. Pinned requests are not on disk yet and are never dropped. */
    private void remember(Submission submission, boolean pin) {
        UUID id = submission.id();
        if (loaded.put(id, submission) != null) loadedBytes -= weights.getOrDefault(id, 0L);
        long weight = weigh(submission);
        weights.put(id, weight);
        loadedBytes += weight;
        if (pin) pinned.add(id);
        trim();
    }

    private void trim() {
        var iterator = loaded.entrySet().iterator();
        while (loadedBytes > MAXIMUM_CACHE_BYTES && loaded.size() > 1 && iterator.hasNext()) {
            var eldest = iterator.next();
            if (pinned.contains(eldest.getKey())) continue;
            loadedBytes -= weights.getOrDefault(eldest.getKey(), 0L);
            weights.remove(eldest.getKey());
            iterator.remove();
        }
    }

    /** Forgets a request that could not be written. */
    private void discard(UUID id) {
        if (loaded.remove(id) != null) loadedBytes -= weights.getOrDefault(id, 0L);
        weights.remove(id);
        List<Summary> updated = new ArrayList<>(summaries);
        updated.removeIf(summary -> summary.id().equals(id));
        summaries = List.copyOf(updated);
    }

    private static long weigh(Submission submission) {
        long total = 256;
        for (BlockChange change : submission.changes()) total += 64 + change.before().weight() + change.after().weight();
        return total;
    }

    private static Summary summarize(Submission submission) {
        return new Summary(submission.id(), submission.entryId(), submission.author(), submission.title(), submission.baseRevision(),
                submission.createdAt(), submission.status(), submission.reviewer(), submission.reason(), submission.changes().size());
    }

    static byte[] encode(List<BlockChange> changes) throws IOException { return encode(changes, MAXIMUM_CHANGES); }

    static byte[] encode(List<BlockChange> changes, int maximumCount) throws IOException {
        long maximumBytes = maximumBytes(maximumCount);
        if (changes.size() > maximumCount) throw new IOException("Submission is too large.");
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(FORMAT);
            output.writeInt(changes.size());
            for (BlockChange change : changes) {
                output.writeInt(change.position().blockX());
                output.writeInt(change.position().blockY());
                output.writeInt(change.position().blockZ());
                writeSnapshot(output, change.before());
                writeSnapshot(output, change.after());
                if (bytes.size() > maximumBytes) throw new IOException("Block entity proposal data is too large.");
            }
        }
        return bytes.toByteArray();
    }

    private static void writeSnapshot(DataOutputStream output, BlockSnapshot snapshot) throws IOException {
        output.writeUTF(snapshot.blockData());
        byte[] structure = snapshot.structure();
        if (structure.length > MAXIMUM_STRUCTURE_BYTES) throw new IOException("Block entity snapshot is too large.");
        output.writeInt(structure.length);
        output.write(structure);
    }

    static List<BlockChange> decode(byte[] bytes) throws IOException { return decode(bytes, MAXIMUM_CHANGES); }

    static List<BlockChange> decode(byte[] bytes, int maximumCount) throws IOException {
        if (bytes.length > maximumBytes(maximumCount)) throw new IOException("Snapshot data is too large.");
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (input.readInt() != FORMAT) throw new IOException("Unsupported blueprint snapshot.");
            int count = input.readInt();
            if (count < 0 || count > maximumCount) throw new IOException("Invalid blueprint change count.");
            List<BlockChange> changes = new ArrayList<>(count);
            var positions = new java.util.HashSet<BlockPosition>();
            for (int index = 0; index < count; index++) {
                BlockPosition position = new BlockPosition(input.readInt(), input.readInt(), input.readInt());
                if (!positions.add(position)) throw new IOException("Duplicate blueprint position.");
                changes.add(new BlockChange(position, readSnapshot(input), readSnapshot(input)));
            }
            if (input.read() != -1) throw new IOException("Unexpected trailing blueprint data.");
            return List.copyOf(changes);
        }
    }

    private static long maximumBytes(int maximumCount) {
        return Math.max(MAXIMUM_CHANGE_BYTES, MAXIMUM_CHANGE_BYTES / MAXIMUM_CHANGES * (long) maximumCount);
    }

    private static BlockSnapshot readSnapshot(DataInputStream input) throws IOException {
        String data = input.readUTF();
        int length = input.readInt();
        if (length < 0 || length > MAXIMUM_STRUCTURE_BYTES) throw new IOException("Invalid block entity size.");
        byte[] structure = input.readNBytes(length);
        if (structure.length != length) throw new IOException("Incomplete block entity snapshot.");
        return new BlockSnapshot(data, structure);
    }
}
