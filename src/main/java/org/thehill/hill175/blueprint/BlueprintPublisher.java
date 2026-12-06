package org.thehill.hill175.blueprint;

import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.LongStream;

/**
 * Staff operations on the shared blueprint: approving a request, rolling back, saving staff edits and taking
 * recovery snapshots. Every stage runs where it belongs. Reading, hashing, encoding, whole-world copies and journal
 * files run on worker threads; block reads and writes run on the server thread a few at a time within the tick
 * budget. While one of these runs the blueprint is frozen and its autosave is off, so a copy made on a worker always
 * sees a world that is not being written. The caller sets the blueprint busy flag.
 */
final class BlueprintPublisher {
    private static final String INTERRUPTED = "Blueprint update interrupted. Further editing and merges are blocked until successful restart recovery.";
    private static final int COPY_ATTEMPTS = 3;

    /** What the publisher needs from the blueprint service. */
    interface Host {
        JavaPlugin plugin();
        World blueprint();
        Path folder();
        BlueprintRepository submissions();
        BlueprintBackups backups();
        BlueprintBackupStore.Guard backupGuard();
        TickWork work();
        ChunkTickets tickets();
        Executor workers();
        Executor mainThread();
        long latestRevision() throws IOException;
        CompletableFuture<List<BlockChange>> packet(long number);
        void requirePending(BlueprintRepository.Submission submission);
        void clearReviews();
        void blueprintChanging();
        void failClosed(String message, Exception exception);
        void published(long number, UUID submissionId, UUID entryId);
    }

    /** One blueprint update. {@code created} is a new staff submission to record first; otherwise {@code submissionId} is waiting. */
    record Publication(String actor, UUID submissionId, BlueprintRepository.Submission created, List<BlockChange> writes,
                       boolean apply, String backupReason, Function<String, String> detail) { }

    record Published(String number, String backup) { }

    private final Host host;

    BlueprintPublisher(Host host) { this.host = host; }

    // ---------------------------------------------------------------- entry points

    /** Merges a waiting request into the blueprint. {@code progress} receives short status lines for the reviewer. */
    CompletableFuture<Published> approve(String actor, UUID submissionId, BlueprintService.ConflictChoice choice, Consumer<String> progress) {
        Executor main = host.mainThread();
        return host.submissions().load(submissionId, host.workers()).thenComposeAsync(submission -> {
            host.requirePending(submission);
            progress.accept("Checking \"" + submission.title() + "\" against the shared blueprint...");
            return plan(submission).thenApply(plan -> new Planned(submission, plan));
        }, main).thenComposeAsync(planned -> {
            var submission = planned.submission();
            int conflicts = planned.plan().conflicts().size();
            if (conflicts > 0 && choice == BlueprintService.ConflictChoice.REFUSE) {
                throw new IllegalStateException(conflicts + " blocks conflict with the current blueprint. Choose whether the blueprint or the student's blocks win there.");
            }
            List<BlockChange> writes = planned.plan().writes(choice == BlueprintService.ConflictChoice.USE_PROPOSAL);
            if (writes.isEmpty()) throw new IllegalStateException("Nothing would change: the blueprint already matches this request. Deny it instead.");
            progress.accept("Saving a recovery snapshot, then merging " + writes.size() + " blocks. The server keeps running; this can take a little while...");
            return publish(new Publication(actor, submission.id(), null, writes, true, "Before blueprint approval " + submission.id(), revision -> {
                String detail = "Added as blueprint update #" + revision;
                if (conflicts > 0) detail += choice == BlueprintService.ConflictChoice.USE_PROPOSAL
                        ? "; the student's blocks replaced " + conflicts + " conflicting blocks"
                        : "; " + conflicts + " conflicting blocks kept the blueprint version";
                return detail;
            }));
        }, main);
    }

    /** Makes the blueprint look like version {@code target} again, as a new update. */
    CompletableFuture<Published> rollback(String actor, long target, long latest, Consumer<String> progress) {
        Executor main = host.mainThread();
        List<CompletableFuture<List<BlockChange>>> loads = LongStream.rangeClosed(target + 1, latest).mapToObj(host::packet).toList();
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new))
                .thenApplyAsync(ignored -> BlueprintMerge.wanted(loads.stream().map(CompletableFuture::join).toList()), host.workers())
                .thenComposeAsync(this::revert, main).thenComposeAsync(changes -> {
                    if (changes.isEmpty()) throw new IllegalStateException("The shared blueprint already looks like update #" + target + ".");
                    progress.accept("Saving a recovery snapshot, then rolling back " + changes.size() + " blocks. The server keeps running; this can take a little while...");
                    return publishStaff(actor, "Rolled back to update #" + target, changes, true, "Before Rolled back to update #" + target, latest);
                }, main);
    }

    /** Records staff edits that are already in the blueprint world as one update. */
    CompletableFuture<Published> publishEdits(String actor, String title, List<BlockChange> changes) {
        try { return publishStaff(actor, title, changes, false, null, host.latestRevision()); }
        catch (IOException exception) { return CompletableFuture.failedFuture(exception); }
    }

    private CompletableFuture<Published> publishStaff(String actor, String title, List<BlockChange> changes, boolean apply,
                                                      String backupReason, long baseRevision) {
        return publish(staffPublication(actor, title, changes, apply, backupReason, baseRevision));
    }

    /** A staff update: recorded as a new request of the reserved staff entry, then published like any other. */
    Publication staffPublication(String actor, String title, List<BlockChange> changes, boolean apply, String backupReason, long baseRevision) {
        if (changes.size() > BlueprintRepository.MAXIMUM_CHANGES) {
            throw new IllegalStateException("That changes " + changes.size() + " blocks; one update can hold " + BlueprintRepository.MAXIMUM_CHANGES + ".");
        }
        var submission = new BlueprintRepository.Submission(UUID.randomUUID(), BlueprintService.STAFF_ENTRY, actor, title, Long.toString(baseRevision),
                Instant.now(), BlueprintRepository.Status.PENDING, "", "", changes);
        return new Publication(actor, submission.id(), submission, changes, apply, backupReason, number -> title + " (update #" + number + ")");
    }

    /** Saves and checksums a recovery snapshot of the blueprint. */
    CompletableFuture<String> backupOnly(String reason) {
        Executor main = host.mainThread();
        World world = host.blueprint();
        world.setAutoSave(false);
        return backup(reason, "Blueprint recovery snapshot failed; further editing/approval is blocked.", 1)
                .whenCompleteAsync((id, error) -> world.setAutoSave(true), main);
    }

    /**
     * The same update, done right now on the calling thread. Only for shutdown, when nobody is waiting and no
     * tick budget matters.
     */
    String publishNow(Publication request) throws IOException {
        Run run = new Run(request);
        run.worldFolder = host.blueprint().getWorldFolder().toPath();
        if (request.created() != null) host.submissions().create(request.created());
        writeJournal(run);
        host.blueprint().save(true);
        export(run);
        BlueprintWorldFiles.selectTemplate(host.plugin(), run.exported);
        host.published(Long.parseLong(run.number), request.submissionId(), entryOf(run));
        return run.number;
    }

    // ---------------------------------------------------------------- the stages of one update

    private final class Run {
        final Publication request;
        Path worldFolder;
        String backup = "";
        String number;
        Properties journal;
        Path transaction;
        Path exported;

        Run(Publication request) { this.request = request; }
    }

    private record Planned(BlueprintRepository.Submission submission, BlueprintMerge.Plan plan) { }

    private CompletableFuture<Published> publish(Publication request) {
        Executor main = host.mainThread();
        Run run = new Run(request);
        World world = host.blueprint();
        world.setAutoSave(false);
        run.worldFolder = world.getWorldFolder().toPath();
        return backupStage(run).thenComposeAsync(this::createStage, main).thenComposeAsync(this::journalStage, main)
                .thenComposeAsync(this::commitStages, main).thenApplyAsync(this::finishStage, main)
                .whenCompleteAsync((published, error) -> world.setAutoSave(true), main);
    }

    private CompletableFuture<Run> backupStage(Run run) {
        String reason = run.request.backupReason();
        if (reason == null) return CompletableFuture.completedFuture(run);
        return backup(reason, "Mandatory premerge recovery snapshot failed; no merge was started and further editing/approval is blocked.", 1)
                .thenApply(id -> { run.backup = id; return run; });
    }

    private CompletableFuture<Run> createStage(Run run) {
        BlueprintRepository.Submission created = run.request.created();
        if (created == null) return CompletableFuture.completedFuture(run);
        return CompletableFuture.supplyAsync(() -> call(() -> { host.submissions().create(created); return run; }), host.workers());
    }

    private CompletableFuture<Run> journalStage(Run run) {
        return workerStage("Premerge journal could not be saved. No merge was started; further editing/approval is blocked.", () -> {
            writeJournal(run);
            return run;
        });
    }

    /** From here on the blueprint may be half changed, so any failure blocks editing until restart recovery. */
    private CompletableFuture<Run> commitStages(Run run) {
        Executor main = host.mainThread();
        host.clearReviews();
        host.blueprintChanging();
        return applyStage(run).thenComposeAsync(this::exportStage, main).handleAsync((result, error) -> {
            if (error == null) return result;
            Throwable cause = unwrap(error);
            host.failClosed(INTERRUPTED, cause instanceof Exception exception ? exception : new IOException(cause));
            throw new CompletionException(new IOException("Update interrupted. Its rollback journal is retained; restart for recovery before further edits.", cause));
        }, main);
    }

    private CompletableFuture<Run> applyStage(Run run) {
        World world = host.blueprint();
        if (!run.request.apply()) return CompletableFuture.completedFuture(saved(world, run));
        return applyBlocks(world, run.request.writes()).thenApply(done -> saved(world, run));
    }

    private Run saved(World world, Run run) {
        world.save(true);
        return run;
    }

    private CompletableFuture<Run> exportStage(Run run) {
        return CompletableFuture.supplyAsync(() -> call(() -> { export(run); return run; }), host.workers());
    }

    private Published finishStage(Run run) {
        BlueprintWorldFiles.selectTemplate(host.plugin(), run.exported);
        host.published(Long.parseLong(run.number), run.request.submissionId(), entryOf(run));
        return new Published(run.number, run.backup);
    }

    // ---------------------------------------------------------------- stage bodies

    /** Writes the rollback packet and the transaction journal. Worker thread. */
    private void writeJournal(Run run) throws IOException {
        Path folder = host.folder();
        long latest = host.latestRevision();
        Properties journal = new Properties();
        journal.setProperty("submission", run.request.submissionId().toString());
        journal.setProperty("reviewer", run.request.actor());
        journal.setProperty("backup", run.backup);
        journal.setProperty("previousRevision", Long.toString(latest));
        journal.setProperty("newRevision", Long.toString(Math.addExact(latest, 1)));
        journal.setProperty("previousExport", BlueprintFiles.readProperties(folder.resolve("current.properties")).getProperty("export"));
        byte[] packet = BlueprintRepository.encode(run.request.writes());
        BlueprintFiles.atomicWrite(folder.resolve("merge-rollback.bin"), packet);
        journal.setProperty("rollbackSha256", BlueprintFiles.digest(packet));
        Path transaction = folder.resolve("merge.properties");
        BlueprintFiles.writeProperties(transaction, journal);
        run.journal = journal;
        run.transaction = transaction;
        run.number = journal.getProperty("newRevision");
    }

    /** Copies the saved world, moves the revision pointer, records the decision and completes the journal. Worker thread. */
    private void export(Run run) throws IOException {
        Path folder = host.folder();
        String exportName = "revision-" + run.number + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path export = folder.resolve("exports").resolve(exportName);
        copyStable(run.worldFolder, export);
        BlueprintWorldFiles.writeRevisionMarker(export, Long.parseLong(run.number));
        run.exported = export;
        Properties current = BlueprintFiles.readProperties(folder.resolve("current.properties"));
        current.setProperty("revision", run.number);
        current.setProperty("export", exportName);
        BlueprintFiles.writeProperties(folder.resolve("current.properties"), current);
        BlueprintWorldFiles.validatedTemplate(folder, run.worldFolder);
        run.journal.setProperty("export", exportName);
        BlueprintFiles.writeProperties(run.transaction, run.journal);
        String detail = run.request.detail().apply(run.number);
        join(host.submissions().decideLater(run.request.submissionId(), BlueprintRepository.Status.APPROVED, run.request.actor(), detail));
        completeJournal(folder, run.request.submissionId());
        host.plugin().getLogger().info("Blueprint update #" + run.number + " published; export " + exportName + ".");
    }

    private static void copyStable(Path source, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try { BlueprintWorldFiles.copyWorld(source, target); return; }
            catch (BlueprintFiles.ChangedWhileCopying changed) {
                if (attempt >= COPY_ATTEMPTS) throw changed;
                pause(200);
            }
        }
    }

    /** The retained applied-change file is the update packet that personal campuses merge. Returns the new revision. */
    static long completeJournal(Path folder, UUID submissionId) throws IOException {
        Path transaction = folder.resolve("merge.properties");
        Path rollback = folder.resolve("merge-rollback.bin");
        if (Files.exists(rollback)) BlueprintFiles.atomicWrite(folder.resolve("merge-complete-" + submissionId + ".bin"), Files.readAllBytes(rollback));
        long number = Long.parseLong(BlueprintFiles.readProperties(transaction).getProperty("newRevision"));
        BlueprintFiles.move(transaction, folder.resolve("merge-complete-" + submissionId + ".properties"));
        return number;
    }

    private UUID entryOf(Run run) {
        return run.request.created() != null ? run.request.created().entryId() : entryOfWaiting(run.request.submissionId());
    }

    private UUID entryOfWaiting(UUID submissionId) {
        try {
            return host.submissions().summaries().stream().filter(summary -> summary.id().equals(submissionId)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("The request is gone.")).entryId();
        } catch (IOException exception) { throw new IllegalStateException(exception); }
    }

    // ---------------------------------------------------------------- blocks and snapshots

    /** Checks a request against the blueprint a few blocks per tick. Completes on the server thread. */
    CompletableFuture<BlueprintMerge.Plan> plan(BlueprintRepository.Submission submission) {
        World world = host.blueprint();
        ChunkHold hold = new ChunkHold(host.tickets(), world);
        try {
            var scan = new BudgetedMerge.PlanScan(submission.changes(), new BukkitBlueprintBlocks(world), hold);
            return host.work().submit(BlockJobs.ScanAndApply.readOnly(scan, hold::close)).thenApply(BudgetedMerge.PlanScan::plan);
        } catch (IOException exception) {
            hold.close();
            return CompletableFuture.failedFuture(exception);
        }
    }

    private CompletableFuture<List<BlockChange>> revert(java.util.Map<BlockPosition, BlockSnapshot> wanted) {
        World world = host.blueprint();
        ChunkHold hold = new ChunkHold(host.tickets(), world);
        var scan = BudgetedMerge.RevertScan.of(wanted, new BukkitBlueprintBlocks(world), hold);
        return host.work().submit(BlockJobs.ScanAndApply.readOnly(scan, hold::close)).thenApply(BudgetedMerge.RevertScan::changes);
    }

    /** Loads the chunks the writes touch without blocking, then writes the blocks a few per tick. */
    CompletableFuture<Void> applyBlocks(World world, List<BlockChange> writes) {
        ChunkHold hold = new ChunkHold(host.tickets(), world);
        java.util.Set<Long> chunks = new java.util.LinkedHashSet<>();
        for (BlockChange change : writes) chunks.add(BudgetedMerge.chunkOf(change.position()));
        List<CompletableFuture<?>> loads = chunks.stream().map(key -> hold.load(ChunkTickets.chunkX(key), ChunkTickets.chunkZ(key))).collect(java.util.stream.Collectors.toList());
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).thenComposeAsync(ignored ->
                host.work().submit(new BlockJobs.Apply(new BudgetedMerge.Writer(writes, new BukkitBlueprintBlocks(world)), hold::close)).<Void>thenApply(count -> null),
                host.mainThread()).whenComplete((done, error) -> { if (error != null) hold.close(); });
    }

    private CompletableFuture<String> backup(String reason, String failClosedMessage, int attempt) {
        Executor main = host.mainThread();
        BlueprintBackups.Prepared prepared;
        try { prepared = host.backups().prepare(host.blueprint()); }
        catch (IOException | RuntimeException exception) {
            host.failClosed(failClosedMessage, exception instanceof IOException ? exception : new IOException(exception));
            return CompletableFuture.failedFuture(exception);
        }
        return CompletableFuture.supplyAsync(() -> call(() -> host.backups().capture(prepared, reason, host.backupGuard())), host.workers())
                .handleAsync((id, error) -> {
                    if (error == null) return CompletableFuture.completedFuture(id);
                    Throwable cause = unwrap(error);
                    if (cause instanceof BlueprintFiles.ChangedWhileCopying) {
                        if (attempt < COPY_ATTEMPTS) return backup(reason, failClosedMessage, attempt + 1);
                        return CompletableFuture.<String>failedFuture(new IllegalStateException(
                                "The blueprint kept changing while it was being copied, so nothing was changed. Try again in a moment."));
                    }
                    host.failClosed(failClosedMessage, cause instanceof Exception exception ? exception : new IOException(cause));
                    return CompletableFuture.<String>failedFuture(cause);
                }, main).thenCompose(Function.identity());
    }

    // ---------------------------------------------------------------- plumbing

    private CompletableFuture<Run> workerStage(String failClosedMessage, Callable<Run> body) {
        return CompletableFuture.supplyAsync(() -> call(body), host.workers()).handleAsync((run, error) -> {
            if (error == null) return run;
            Throwable cause = unwrap(error);
            host.failClosed(failClosedMessage, cause instanceof Exception exception ? exception : new IOException(cause));
            throw new CompletionException(cause);
        }, host.mainThread());
    }

    private static <T> T call(Callable<T> body) {
        try { return body.call(); }
        catch (RuntimeException exception) { throw exception; }
        catch (Exception exception) { throw new CompletionException(exception); }
    }

    private static <T> T join(CompletableFuture<T> future) throws IOException {
        try { return future.join(); }
        catch (CompletionException exception) {
            if (exception.getCause() instanceof IOException io) throw io;
            if (exception.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IOException(exception.getCause());
        }
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private static void pause(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
