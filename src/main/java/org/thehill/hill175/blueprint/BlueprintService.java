package org.thehill.hill175.blueprint;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.competition.CompetitionModule;
import org.thehill.hill175.data.CompetitionStore;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.Entry;
import org.thehill.hill175.ui.InstructionText;
import org.thehill.hill175.world.WorldModule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.logging.Level;

/**
 * Git-like campus workflow. Each personal campus is a branch of the shared blueprint. Students take a
 * snapshot of their build and send it for approval without pausing their campus. Every approval is
 * stored as an update packet; personal campuses merge updates automatically, and blocks changed on
 * both sides become conflicts that the owner resolves.
 */
public final class BlueprintService implements AutoCloseable {
    private static final Duration SNAPSHOT_LIFETIME = Duration.ofMinutes(20);
    private static final int CONFLICT_LIMIT = 262_144;
    /** How long a campus may keep unsaved blueprint work in memory before one idle save writes it. */
    private static final long SETTLE_NANOS = Duration.ofSeconds(20).toNanos();
    /** Most conflicts one call to {@link #conflicts} reads, so a campus with thousands of them opens in pieces. */
    private static final int CONFLICT_BATCH = 4096;
    private final JavaPlugin plugin;
    private final CompetitionStore store;
    private final CompetitionModule competition;
    private final WorldModule worlds;
    private final Path folder;
    private final BlueprintRepository submissions;
    private final BlueprintBackups backups;
    private final BlueprintOutlines outlines;
    private final BlueprintReview reviews;
    private final Map<UUID, Branch> branches = new HashMap<>();
    private final Map<String, UUID> branchByWorld = new HashMap<>();
    private final Map<Long, Approval> approvals = new HashMap<>();
    /** Worker threads for reading, hashing, decoding and copying; the server thread only slices block work. */
    private final ExecutorService workers = Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
        private final AtomicInteger count = new AtomicInteger();
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "Hill175-Blueprint-Worker-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    });
    private final Executor serverThread;
    private final ChunkTickets tickets;
    private final TickWork work;
    private final PacketCache packets = new PacketCache(workers, 8);
    private final BranchWriter<UUID, BranchState> branchWriter;
    private final BlueprintPublisher publisher;
    private final Set<UUID> staging = new HashSet<>();
    private final Set<UUID> resetting = new HashSet<>();
    /** Campuses that are being updated or are applying the owner's choices; their blocks cannot be edited meanwhile. */
    private final Set<UUID> busyCampuses = new HashSet<>();
    /** Campuses whose owner asked for the newest update (sending, resetting), so a closed campus may be opened for it. */
    private final Set<UUID> urgent = new HashSet<>();
    /** Campuses whose in-memory sync or reset state is not yet known to be in their saved world files. */
    private final Set<UUID> unsettled = new LinkedHashSet<>();
    private boolean syncRunning;
    /** Counts blueprint changes, so a long snapshot can tell that the blueprint moved while it was being taken. */
    private long blueprintEpoch;
    private volatile long latestRevision = -1;
    /** Staff edits of the live blueprint: each touched chunk as it was before its first edit. */
    private final Map<Long, BlueprintStage.Side> draft = new HashMap<>();
    private final Map<BlockPosition, BlockSnapshot> draftOverrides = new HashMap<>();
    private final Map<UUID, String> editors = new LinkedHashMap<>();
    private final Set<String> previews = new HashSet<>();
    private boolean committingDraft;
    private long lastDraftEdit;
    private static final long DRAFT_IDLE_NANOS = Duration.ofMinutes(2).toNanos();
    private final Set<String> failedWorlds = new HashSet<>();
    private final LinkedHashSet<UUID> syncQueue = new LinkedHashSet<>();
    private Predicate<String> textAllowed = text -> false;
    private PlayerScreens screens;
    private World blueprint;
    private long editSequence;
    private boolean initialized;
    /** A staff operation (merge, rollback, save, backup) is running; the blueprint is frozen until it ends. */
    private boolean busy;
    private boolean closing;
    private boolean failed;

    /** Player screens live in the UI package; commands and notices open them through this hook. */
    public interface PlayerScreens {
        void send(Player player);
        void conflicts(Player player);
        void review(Player player);
        void visit(Player player);
    }

    /** Staff edits and rollbacks are recorded as updates of this reserved entry; no campus has it. */
    static final UUID STAFF_ENTRY = UUID.nameUUIDFromBytes("hill175:blueprint-staff".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    public record Revision(long number, String title, String author, Instant when, boolean staff) { }

    public enum ConflictChoice { REFUSE, KEEP_BLUEPRINT, USE_PROPOSAL }

    /** A point-in-time snapshot of a campus compared with the blueprint revision it is based on. */
    public record Snapshot(UUID entryId, String author, long revision, Instant takenAt,
                           List<BlockChange> changes, List<ChangeAreas.Area> areas) {
        public Snapshot {
            changes = List.copyOf(changes);
            areas = List.copyOf(areas);
        }
    }

    public record Overview(Entry entry, boolean updating, long revision, int conflicts,
                           BlueprintRepository.Summary waiting, BlueprintRepository.Summary lastDecision) { }

    public record CampusConflict(BlockPosition position, BlockSnapshot mine, BlockSnapshot blueprint) { }

    private record Approval(UUID submission, UUID entryId) { }

    static final class Branch {
        final UUID entryId;
        final String owner;
        final String world;
        final UUID worldId;
        final String bounds;
        final String legacyBaseline;
        long syncedThrough;
        /** The newest update the campus's saved world files are known to contain; only this is written to the journal. */
        long durableThrough;
        long notifiedThrough;
        String seenDecision = "";
        final Set<String> chunks = new HashSet<>();
        /** Chunks a reset emptied that the saved world files may still show; they stay in the saved journal until the world is saved. */
        final Set<String> unsettledChunks = new HashSet<>();
        /** Chunks whose surroundings are already in {@link #chunks}, so an edit there costs one map write. */
        final Set<Long> centers = new HashSet<>();
        /** Edit sequence of the last change centred on each chunk (see {@link ChunkTickets#key}). */
        final Map<Long, Long> lastEdit = new HashMap<>();
        final Map<BlockPosition, BlockChange> conflicts = new TreeMap<>();
        /** Conflicts whose blueprint blocks are being written right now; they are neither listed nor decided again. */
        final Set<BlockPosition> resolving = new HashSet<>();
        /** The conflicts the saved world files are known to agree with, while newer work is unsaved; null when everything is saved. */
        Map<BlockPosition, BlockChange> durableConflicts;
        boolean snapshotDirty = true;
        /** Immutable copy of the conflicts handed to the writer, rebuilt only when they change. */
        List<BlockChange> conflictSnapshot = List.of();
        long conflictsVersion;
        /** Written only by the journal writer thread. */
        volatile String conflictFile;
        volatile String conflictDigest;
        volatile long writtenConflictsVersion;
        long settleAfter;
        int checkedTick = -1;
        Entry checkedEntry;
        boolean intact;

        Branch(UUID entryId, String owner, String world, UUID worldId, String bounds, String legacyBaseline) {
            this.entryId = entryId;
            this.owner = owner;
            this.world = world;
            this.worldId = worldId;
            this.bounds = bounds;
            this.legacyBaseline = legacyBaseline;
        }
    }

    /** Everything the journal writer needs for one branch, copied on the server thread so it can write without it. */
    private record BranchState(Branch branch, long notifiedThrough, long syncedThrough, String seenDecision, List<String> chunks,
                               long conflictsVersion, List<BlockChange> conflicts) { }

    public BlueprintService(JavaPlugin plugin, CompetitionStore store, CompetitionModule competition, WorldModule worlds) {
        this.plugin = plugin;
        this.store = store;
        this.competition = competition;
        this.worlds = worlds;
        folder = plugin.getDataFolder().toPath().resolve("blueprint");
        try {
            submissions = new BlueprintRepository(folder.resolve("submissions"));
            backups = new BlueprintBackups(plugin);
        } catch (IOException exception) { throw new UncheckedIOException(exception); }
        serverThread = task -> {
            if (!plugin.isEnabled()) return;
            if (Bukkit.isPrimaryThread()) task.run();
            else Bukkit.getScheduler().runTask(plugin, task);
        };
        tickets = new ChunkTickets(plugin);
        work = new TickWork(plugin, Budget.TICK_NANOS);
        branchWriter = new BranchWriter<UUID, BranchState>("Hill175-Blueprint-Journal", plugin.getLogger(),
                (entryId, state) -> writeBranch(state), this::journalFailed);
        publisher = new BlueprintPublisher(new PublisherHost());
        outlines = new BlueprintOutlines(plugin);
        reviews = new BlueprintReview(plugin, this, competition, outlines);
    }

    public static Path prepareTemplate(JavaPlugin plugin) {
        try { return BlueprintWorldFiles.prepareTemplate(plugin); }
        catch (IOException exception) { throw new UncheckedIOException("Cannot prepare the accepted blueprint.", exception); }
    }

    public void textAllowed(Predicate<String> predicate) { textAllowed = java.util.Objects.requireNonNull(predicate); }
    public void playerScreens(PlayerScreens screens) { this.screens = java.util.Objects.requireNonNull(screens); }

    public void initialize() {
        requireMainThread();
        try {
            blueprint = BlueprintWorldFiles.load(plugin, "hill_blueprint", false);
            recoverMerge();
            withdrawInterruptedStaffChanges();
            deleteLeftoverPreviews();
            loadApprovals();
            loadBranches();
            prepareTemplate(plugin);
            initialized = true;
            for (World world : Bukkit.getWorlds()) worldLoaded(world);
            warmPendingRequests();
            plugin.getServer().getScheduler().runTaskTimer(plugin, this::autoSync, 20L, 10L);
        } catch (Exception exception) { failClosed("Blueprint initialization/recovery failed; editing and approval are blocked.", exception); }
        outlines.start();
        reviews.start();
    }

    public BlueprintListener listener() { return new BlueprintListener(this); }
    public BlueprintCommands commands() { return new BlueprintCommands(this); }
    public BlueprintRepository repository() { return submissions; }
    public BlueprintBackups backups() { return backups; }
    public BlueprintReview reviewControls() { return reviews; }
    public BlueprintOutlines outlines() { return outlines; }
    World acceptedWorld() { requireMainThread(); requireReady(); return blueprint; }
    public void openReview(Player player) { requireReviewer(player); screens().review(player); }
    public PlayerScreens screens() {
        if (screens == null) throw new IllegalStateException("Blueprint menus are not ready yet.");
        return screens;
    }

    // ---------------------------------------------------------------- branches

    public void registerBranch(Entry entry) {
        requireMainThread();
        ensureCanCreateBranch();
        if (branches.containsKey(entry.id())) throw new IllegalStateException("This campus is already connected to the blueprint.");
        requireCanonicalOwner(entry, soleOwner(entry));
        if (!entry.worldName().matches("hill_(people|place)_[a-f0-9]{12}")) throw new IllegalArgumentException("Blueprint branches require a private campus copy.");
        World world = Bukkit.getWorld(entry.worldName());
        if (world == null) throw new IllegalStateException("The new campus copy is not ready.");
        try {
            long latest = latestRevision();
            long copied = BlueprintWorldFiles.revisionMarker(world.getWorldFolder().toPath()).orElse(latest);
            if (copied < 0 || copied > latest) throw new IOException("The new campus records an unknown blueprint revision.");
            Branch branch = new Branch(entry.id(), soleOwner(entry), entry.worldName(), world.getUID(), bounds(entry), null);
            branch.syncedThrough = copied;
            branch.durableThrough = copied;
            branch.notifiedThrough = copied;
            writeBranch(stateOf(branch));
            index(branch);
            quiet(world);
            if (copied < latest) requestSync(entry.id(), false);
        } catch (Exception exception) {
            failedWorlds.add(entry.worldName());
            failClosed("Cannot record the new campus branch; editing was stopped.", exception);
            throw new IllegalStateException("The campus could not be connected to the blueprint. Staff must check the server log.", exception);
        }
    }

    public boolean isRegistered(Entry entry) { return entry != null && branches.containsKey(entry.id()); }

    public void ensureCanCreateBranch() {
        requireMainThread();
        requireReady();
        if (busy || committingDraft) throw new IllegalStateException("The blueprint is being saved. Try again in a moment.");
    }

    /** Campuses never pause for review; they stop for recovery, and briefly while an update or reset is being applied to them. */
    public boolean isFrozen(Entry entry) {
        if (entry == null) return true;
        if (!initialized || failed || closing || failedWorlds.contains(entry.worldName())) return true;
        UUID id = entry.id();
        if (resetting.contains(id) || busyCampuses.contains(id)) return true;
        Branch branch = branches.get(id);
        return branch != null && !validBranch(entry, branch);
    }

    /**
     * Campuses are compared block by block with the blueprint, which has no random ticks. A campus with
     * random ticks would decay grass and leaves on its own, and those changes would look like student edits.
     * A campus that opens while behind the blueprint is brought up to date.
     */
    public void worldLoaded(World world) {
        UUID id = branchByWorld.get(world.getName());
        if (id == null) return;
        quiet(world);
        requestSync(id, false);
    }

    /** A player entered a campus world: if the campus is behind the blueprint it is brought up to date. */
    void campusEntered(World world) {
        if (world == null) return;
        UUID id = branchByWorld.get(world.getName());
        if (id != null) requestSync(id, false);
    }

    private static void quiet(World world) {
        world.setGameRule(org.bukkit.GameRules.RANDOM_TICK_SPEED, 0);
    }

    public boolean isCampus(World world) { return world != null && branchByWorld.containsKey(world.getName()); }

    /** Natural block changes (decay, spread, fading) never happen in campuses or the blueprint. */
    public boolean stopsNaturalChanges(World world) {
        return world != null && (branchByWorld.containsKey(world.getName()) || isBlueprint(world) || protects(world));
    }

    public boolean isBlueprint(World world) { return world != null && blueprint != null && world.equals(blueprint); }

    /** The shared blueprint can only change while staff are editing it. Saved versions and previews never change. */
    public boolean protects(World world) {
        if (world == null) return false;
        if (isBlueprint(world)) return editors.isEmpty() || committingDraft || failed || closing || !initialized || busy;
        String name = world.getName();
        UUID entryId = branchByWorld.get(name);
        if (entryId == null) return isProtectedName(name) || failedWorlds.contains(name);
        if (failed || closing || !initialized || resetting.contains(entryId) || busyCampuses.contains(entryId) || failedWorlds.contains(name)) return true;
        Branch branch = branches.get(entryId);
        return branch == null || !intact(branch);
    }

    private static boolean isProtectedName(String name) {
        return name.startsWith("hill_bp_") || name.startsWith("hill_replay_") || name.equals("hill_blueprint");
    }

    /**
     * Whether the campus's record and bounds still match its branch. This is asked for every block event, so
     * the answer is kept for the rest of the tick (an entry only changes through staff actions, never mid-tick).
     */
    private boolean intact(Branch branch) {
        int tick = Bukkit.getCurrentTick();
        Entry entry = store.entry(branch.entryId).orElse(null);
        if (branch.checkedTick == tick && branch.checkedEntry == entry) return branch.intact;
        branch.checkedTick = tick;
        branch.checkedEntry = entry;
        branch.intact = entry != null && validBranch(entry, branch);
        return branch.intact;
    }

    /** Whether this player may change blocks or containers in this world, as far as the blueprint is concerned. */
    public boolean mayChange(Player player, World world) {
        return !protects(world) && (!isBlueprint(world) || editor(player));
    }

    /**
     * Records the edited chunk and its neighbors before a block changes. This only updates memory and queues the
     * journal for the background writer, so an edit costs two map writes and a new area costs one queue entry.
     */
    public boolean changed(World world, int blockX, int blockZ) {
        if (world == null) return true;
        if (isBlueprint(world)) return !protects(world) && captureDraft(blockX, blockZ);
        if (protects(world)) return false;
        UUID entryId = branchByWorld.get(world.getName());
        if (entryId == null) return true;
        Branch branch = branches.get(entryId);
        if (!world.getUID().equals(branch.worldId)) {
            failedWorlds.add(world.getName());
            failClosed("Campus world identity no longer matches its branch.", new IOException(world.getName()));
            return false;
        }
        int chunkX = blockX >> 4;
        int chunkZ = blockZ >> 4;
        long center = ChunkTickets.key(chunkX, chunkZ);
        branch.lastEdit.put(center, ++editSequence);
        if (!branch.centers.add(center)) return true;
        if (addSurroundingChunks(branch, chunkX, chunkZ)) persist(branch);
        return true;
    }

    private static boolean addSurroundingChunks(Branch branch, int chunkX, int chunkZ) {
        boolean added = false;
        for (int x = chunkX - 1; x <= chunkX + 1; x++) {
            for (int z = chunkZ - 1; z <= chunkZ + 1; z++) added |= branch.chunks.add(x + "," + z);
        }
        return added;
    }

    // ---------------------------------------------------------------- player workflow

    public void visit(Player player) { requireAuthenticated(player); requireReady(); screens().visit(player); }

    /** The shared blueprint, for visiting. */
    public World blueprintWorld() { requireMainThread(); requireReady(); return blueprint; }

    // ---------------------------------------------------------------- staff editing of the shared blueprint

    public boolean editor(Player player) {
        return player != null && editors.containsKey(player.getUniqueId()) && isBlueprint(player.getWorld());
    }

    /** Whether staff edits of the shared blueprint are waiting to be saved. */
    public boolean drafting() { return !draft.isEmpty() || committingDraft; }

    /** Takes a staff member into the shared blueprint to build. Their edits become one update when saved. */
    public void startEditing(Player player) {
        requireMainThread();
        requireReviewer(player);
        ensureCanCreateBranch();
        if (committingDraft) throw new IllegalStateException("The last blueprint edits are still being saved. Try again in a moment.");
        blueprintEpoch++;
        editors.put(player.getUniqueId(), competition.participantKey(player));
        if (!isBlueprint(player.getWorld()) && !player.teleport(blueprint.getSpawnLocation().clone().add(0.5, 1, 0.5))) {
            editors.remove(player.getUniqueId());
            throw new IllegalStateException("Could not open the shared blueprint. Try again.");
        }
        competition.refreshMovementMode(player, player.getLocation());
        player.sendMessage(InstructionText.text("You are editing the shared blueprint. When you leave it, or use /blueprint save, your changes "
                + "become one update and reach every student's campus.", NamedTextColor.GOLD));
    }

    /** Records how each chunk looked before staff first changed it; called before the change happens. */
    private boolean captureDraft(int blockX, int blockZ) {
        try {
            boolean first = draft.isEmpty();
            lastDraftEdit = System.nanoTime();
            BlueprintStage.Bounds bounds = wholeBlueprint();
            for (int chunkX = (blockX >> 4) - 1; chunkX <= (blockX >> 4) + 1; chunkX++) {
                for (int chunkZ = (blockZ >> 4) - 1; chunkZ <= (blockZ >> 4) + 1; chunkZ++) {
                    long key = ChunkTickets.key(chunkX, chunkZ);
                    if (draft.containsKey(key)) continue;
                    org.bukkit.Chunk chunk = blueprint.getChunkAt(chunkX, chunkZ);
                    tickets.acquire(blueprint, chunkX, chunkZ);
                    try { draft.put(key, BlueprintStage.side(chunk, bounds, new long[]{0})); }
                    catch (IOException | RuntimeException exception) {
                        tickets.release(blueprint, chunkX, chunkZ);
                        throw exception;
                    }
                }
            }
            // Unsaved edits must not reach disk; a crash then simply loses them and the blueprint matches its last update.
            if (first) { blueprintEpoch++; blueprint.setAutoSave(false); }
            return true;
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not record a staff blueprint edit; it was cancelled.", exception);
            return false;
        }
    }

    /** Placement changes the world before its event; the replaced block is the true "before" of a freshly recorded chunk. */
    public boolean uncaptured(org.bukkit.block.Block block) {
        return isBlueprint(block.getWorld()) && !draft.containsKey(ChunkTickets.key(block.getX() >> 4, block.getZ() >> 4));
    }

    public void replaced(org.bukkit.block.BlockState state) {
        if (!isBlueprint(state.getWorld()) || !draft.containsKey(ChunkTickets.key(state.getX() >> 4, state.getZ() >> 4))) return;
        draftOverrides.putIfAbsent(new BlockPosition(state.getX(), state.getY(), state.getZ()), new BlockSnapshot(state.getBlockData().getAsString(), null));
    }

    public void saveEdits(CommandSender actor) {
        requireMainThread();
        requireReviewer(actor);
        if (committingDraft) { actor.sendMessage("Saving..."); return; }
        if (draft.isEmpty()) { actor.sendMessage("There are no blueprint edits to save."); return; }
        if (busy) throw new IllegalStateException("The blueprint is busy. Try again in a moment.");
        commitDraft();
    }

    /** Saves automatically when the last editor leaves the shared blueprint. */
    public void editorLeft(Player player) {
        if (editors.remove(player.getUniqueId()) == null) return;
        if (editors.isEmpty() && !draft.isEmpty() && !committingDraft && !busy && initialized && !failed && !closing) commitDraft();
    }

    /**
     * Saves the staff edits as one update. The edited chunks are captured a few per tick, compared on a worker,
     * and published without blocking the server; the blueprint stays frozen until it is done.
     */
    private void commitDraft() {
        committingDraft = true;
        busy = true;
        blueprintEpoch++;
        String author = editors.isEmpty() ? "staff" : editors.values().iterator().next();
        BlueprintStage.Bounds bounds = wholeBlueprint();
        Map<Long, BlueprintStage.Side> before = new HashMap<>(draft);
        Map<BlockPosition, BlockSnapshot> overrides = new HashMap<>(draftOverrides);
        BlueprintStage.captureAfter(work, blueprint, before, bounds)
                .thenApplyAsync(pairs -> compareDraft(pairs, bounds, overrides), workers)
                .thenComposeAsync(changes -> publishDraft(author, changes), serverThread)
                .whenCompleteAsync((published, error) -> draftFinished(published, error), serverThread);
    }

    private CompletableFuture<BlueprintPublisher.Published> publishDraft(String author, List<BlockChange> changes) {
        if (changes.isEmpty()) return CompletableFuture.completedFuture(null);
        return publisher.publishEdits(author, "Staff edit by " + displayName(author), changes);
    }

    private void draftFinished(BlueprintPublisher.Published published, Throwable error) {
        try {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, "Staff blueprint edits could not be saved.", unwrap(error));
                tellEditors("The blueprint edits could not be saved: " + unwrap(error).getMessage());
            } else if (published == null) tellEditors("No blueprint changes to save.");
            else tellEditors("Saved your blueprint edits as update #" + published.number() + ". Every student's campus gets them automatically.");
        } finally { endDraft(); }
    }

    /**
     * Compares the edited chunks before and after, and settles the blocks that were replaced by placement, whose
     * true "before" was recorded separately. Reads only captured snapshots, so it is safe on a worker thread.
     */
    private static List<BlockChange> compareDraft(List<BlueprintStage.Pair> pairs, BlueprintStage.Bounds bounds,
                                                  Map<BlockPosition, BlockSnapshot> overrides) {
        try {
            Map<BlockPosition, BlockChange> changes = new LinkedHashMap<>();
            for (BlockChange change : BlueprintStage.compare(pairs, bounds, BlueprintRepository.MAXIMUM_CHANGES, 0).changes()) changes.put(change.position(), change);
            Map<Long, BlueprintStage.Side> after = new HashMap<>();
            for (BlueprintStage.Pair pair : pairs) after.put(ChunkTickets.key(pair.chunkX(), pair.chunkZ()), pair.after());
            for (var override : overrides.entrySet()) {
                BlockPosition position = override.getKey();
                BlueprintStage.Side side = after.get(ChunkTickets.key(position.blockX() >> 4, position.blockZ() >> 4));
                if (side == null) continue;
                BlockSnapshot now = BlueprintStage.blockAt(side, bounds, position);
                if (now.equals(override.getValue())) changes.remove(position);
                else changes.put(position, new BlockChange(position, override.getValue(), now));
            }
            return List.copyOf(changes.values());
        } catch (IOException exception) { throw new CompletionException(exception); }
    }

    /** Shutdown only: saves staff edits right now on the calling thread, because nobody is waiting on the tick. */
    private void commitDraftNow() {
        committingDraft = true;
        String author = editors.isEmpty() ? "staff" : editors.values().iterator().next();
        try {
            BlueprintStage.Bounds bounds = wholeBlueprint();
            List<BlueprintStage.Pair> pairs = new ArrayList<>();
            for (var entry : draft.entrySet()) {
                int chunkX = ChunkTickets.chunkX(entry.getKey()), chunkZ = ChunkTickets.chunkZ(entry.getKey());
                pairs.add(new BlueprintStage.Pair(chunkX, chunkZ, entry.getValue(), BlueprintStage.side(blueprint.getChunkAt(chunkX, chunkZ), bounds, new long[]{0})));
            }
            List<BlockChange> changes = compareDraft(pairs, bounds, Map.copyOf(draftOverrides));
            if (changes.isEmpty()) { plugin.getLogger().info("No blueprint changes to save."); return; }
            String title = "Staff edit by " + displayName(author);
            String number = publisher.publishNow(publisher.staffPublication(author, title, changes, false, null, latestRevision()));
            plugin.getLogger().info("Saved staff blueprint edits as update #" + number + ".");
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Staff blueprint edits could not be saved.", exception);
        } finally { endDraft(); }
    }

    private void endDraft() {
        for (long key : draft.keySet()) tickets.release(blueprint, ChunkTickets.chunkX(key), ChunkTickets.chunkZ(key));
        draft.clear();
        draftOverrides.clear();
        committingDraft = false;
        busy = false;
        blueprint.setAutoSave(true);
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private void tellEditors(String message) {
        for (UUID id : editors.keySet()) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) player.sendMessage(InstructionText.text(message, NamedTextColor.GOLD));
        }
        plugin.getLogger().info(message);
    }

    private BlueprintStage.Bounds wholeBlueprint() {
        return BlueprintStage.Bounds.of(blueprint, List.of(new BuildRegion(blueprint.getName(), -30_000_000, blueprint.getMinHeight(), -30_000_000,
                30_000_000, blueprint.getMaxHeight() - 1, 30_000_000)));
    }

    private String displayName(String author) {
        return author.equals("staff") || author.equals("console") ? "staff" : competition.displayName(author);
    }

    // ---------------------------------------------------------------- saved versions and rollback

    /** Every blueprint version, newest first. Version 0 is the original campus. */
    public List<Revision> revisions() throws IOException {
        requireReady();
        Map<UUID, BlueprintRepository.Summary> byId = new HashMap<>();
        for (var summary : submissions.summaries()) byId.put(summary.id(), summary);
        List<Revision> result = new ArrayList<>();
        for (long number = approvals.size(); number >= 1; number--) {
            Approval approval = approvals.get(number);
            var summary = byId.get(approval.submission());
            if (summary == null) continue;
            result.add(new Revision(number, summary.title(), displayName(summary.author()), summary.createdAt(), approval.entryId().equals(STAFF_ENTRY)));
        }
        result.add(new Revision(0, "Original campus", "", null, true));
        return List.copyOf(result);
    }

    public long latestUpdate() { return approvals.size(); }

    public boolean ready() { return initialized && !failed && !closing; }

    /** Copies a saved version into a temporary look-only world, off the server thread. */
    public CompletableFuture<World> openPreview(Player staff, long number) {
        requireMainThread();
        requireReviewer(staff);
        requireReady();
        if (drafting()) throw new IllegalStateException("Staff blueprint edits are not saved yet. Save them first.");
        if (number < 0 || number > approvals.size()) throw new IllegalArgumentException("Choose a saved version.");
        Path export;
        try { export = exportOf(number); }
        catch (IOException exception) { throw new IllegalStateException("That version's saved copy could not be found.", exception); }
        String name = "hill_bp_preview_" + UUID.randomUUID().toString().replace("-", "");
        Path target = BlueprintWorldFiles.worldFolder(plugin, name);
        CompletableFuture<World> result = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                BlueprintWorldFiles.copyWorld(export, target);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    try {
                        World world = BlueprintWorldFiles.load(plugin, name, true);
                        previews.add(name);
                        result.complete(world);
                    } catch (Exception exception) { result.completeExceptionally(exception); }
                });
            } catch (Exception exception) { Bukkit.getScheduler().runTask(plugin, () -> result.completeExceptionally(exception)); }
        });
        return result;
    }

    /** Unloads and deletes a preview once nobody is in it. */
    public void closePreview(World world) {
        if (world == null || !previews.contains(world.getName()) || !plugin.isEnabled()) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!world.getPlayers().isEmpty()) return;
            Path folder = world.getWorldFolder().toPath();
            previews.remove(world.getName());
            if (!Bukkit.unloadWorld(world, false)) return;
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try { BlueprintWorldFiles.deletePreview(folder); }
                catch (IOException exception) { plugin.getLogger().log(Level.WARNING, "Could not delete a blueprint preview copy.", exception); }
            });
        }, 2L);
    }

    private Path exportOf(long number) throws IOException {
        Path exports = folder.resolve("exports");
        if (number == 0) return BlueprintFiles.child(exports, "revision-0");
        Approval approval = approvals.get(number);
        String recorded = BlueprintFiles.readProperties(folder.resolve("merge-complete-" + approval.submission() + ".properties")).getProperty("export");
        if (recorded != null) return BlueprintFiles.child(exports, recorded);
        try (var names = Files.list(exports)) {
            List<Path> matches = names.filter(path -> path.getFileName().toString().startsWith("revision-" + number + "-")).toList();
            if (matches.size() != 1) throw new IOException("Saved copy of update " + number + " is missing or ambiguous.");
            return matches.getFirst();
        }
    }

    /**
     * Makes the shared blueprint look like version {@code target} again, as a new update. Each block touched
     * since then takes its state from just before the first later update changed it.
     */
    public CompletableFuture<String> rollback(CommandSender staff, long target) throws IOException {
        requireMainThread();
        requireReviewer(staff);
        ensureCanCreateBranch();
        if (drafting()) throw new IllegalStateException("Staff blueprint edits are not saved yet. Save them first.");
        long latest = latestRevision();
        if (target < 0 || target >= latest) throw new IllegalArgumentException("Choose an older version to roll back to.");
        String actor = actor(staff);
        return runStaff(staff, "The rollback", () -> publisher.rollback(actor, target, latest, line -> tell(staff, NamedTextColor.GRAY, line)))
                .thenApply(published -> {
                    tell(staff, NamedTextColor.GOLD, "Rolled the shared blueprint back to update #" + target + " as update #" + published.number()
                            + ". Every student's campus gets it automatically. Recovery snapshot " + published.backup() + ".");
                    return published.number();
                });
    }

    /**
     * Runs a staff operation that freezes the blueprint until it ends. A failure is reported to the staff member in
     * chat; the returned future then fails and its follow-up steps do not run.
     */
    private <T> CompletableFuture<T> runStaff(CommandSender staff, String what, java.util.function.Supplier<CompletableFuture<T>> start) {
        busy = true;
        CompletableFuture<T> started;
        try { started = start.get(); }
        catch (RuntimeException exception) { busy = false; throw exception; }
        return started.whenCompleteAsync((value, error) -> {
            busy = false;
            if (error == null) return;
            Throwable cause = unwrap(error);
            plugin.getLogger().log(Level.WARNING, what + " stopped.", cause);
            tell(staff, NamedTextColor.RED, what + " stopped: " + cause.getMessage());
        }, serverThread);
    }

    private void tell(CommandSender receiver, NamedTextColor color, String message) {
        receiver.sendMessage(InstructionText.text(message, color));
    }

    private void withdrawInterruptedStaffChanges() throws IOException {
        for (var summary : submissions.summaries()) {
            if (summary.status() != BlueprintRepository.Status.PENDING || !summary.entryId().equals(STAFF_ENTRY)) continue;
            submissions.saveDecision(submissions.read(summary.id()).decide(BlueprintRepository.Status.WITHDRAWN, "server", "Interrupted staff change; rolled back"));
        }
    }

    /** Pending requests are read into memory in the background, so opening one for review never waits on the disk. */
    private void warmPendingRequests() {
        try {
            for (var summary : submissions.summaries()) {
                if (summary.status() == BlueprintRepository.Status.PENDING) warmRequest(summary.id());
            }
        } catch (IOException exception) { plugin.getLogger().log(Level.WARNING, "Could not preload waiting blueprint requests.", exception); }
    }

    /** Reads a request into memory and groups its blocks into areas on a worker thread, so reviewing it needs no disk. */
    void warmRequest(UUID id) {
        submissions.load(id, workers).thenAccept(reviews::prepareAreas).exceptionally(error -> {
            plugin.getLogger().log(Level.WARNING, "Could not load blueprint request " + id, unwrap(error));
            return null;
        });
    }

    /** Checks a request against the blueprint a few blocks per tick. Completes on the server thread. */
    CompletableFuture<BlueprintMerge.Plan> planRequest(BlueprintRepository.Submission submission) {
        requireMainThread();
        requireReady();
        return publisher.plan(submission);
    }

    private void deleteLeftoverPreviews() throws IOException {
        for (Path parent : List.of(plugin.getServer().getWorldContainer().toPath(), BlueprintWorldFiles.dimensionFolder(plugin))) {
            if (!Files.isDirectory(parent)) continue;
            try (var paths = Files.list(parent)) {
                for (Path path : paths.filter(path -> path.getFileName().toString().matches("hill_bp_preview_[a-f0-9]{32}")).toList()) {
                    BlueprintWorldFiles.deletePreview(path);
                }
            }
        }
    }

    // ---------------------------------------------------------------- resetting a campus

    /** Makes the owner's campus match the shared blueprint again. Building pauses while it runs. */
    public CompletableFuture<Integer> reset(Player player) {
        requireMainThread();
        requireAuthenticated(player);
        ensureCanCreateBranch();
        if (drafting()) throw new IllegalStateException("Staff are editing the shared blueprint right now. Try again in a minute.");
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You do not have a campus yet."));
        Entry entry = store.entry(branch.entryId).orElseThrow(() -> new IllegalStateException("Your campus record is unavailable. Ask staff for help."));
        requireOwner(player, entry);
        if (isFrozen(entry)) throw new IllegalStateException("Your campus is busy. Try again in a moment.");
        try {
            if (branch.syncedThrough < latestRevision()) {
                requestSync(branch.entryId, true);
                throw new IllegalStateException("Your campus is getting the newest blueprint update. Try again in a few seconds.");
            }
        } catch (IOException exception) { throw new UncheckedIOException(exception); }
        List<String> chunks = branch.chunks.stream().filter(chunk -> overlaps(entry.editableRegions(), chunk)).sorted().toList();
        World source;
        try { source = openCampus(branch); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
        resetting.add(entry.id());
        refreshWorldPlayers(branch.world);
        CompletableFuture<Integer> result = new CompletableFuture<>();
        if (chunks.isEmpty()) { finishReset(branch, chunks, 0, result); return result; }
        BlueprintStage.run(plugin, work, tickets, source, blueprint, chunks, entry.editableRegions(), BlueprintRepository.MAXIMUM_CHANGES, () -> editSequence)
                .thenCompose(stage -> restoreBlueprintBlocks(source, stage.changes()))
                .whenCompleteAsync((count, error) -> {
                    if (error != null) stopReset(branch, result, unwrap(error));
                    else finishReset(branch, chunks, count, result);
                }, serverThread);
        return result;
    }

    /** Writes the blueprint's version of every changed block into the campus, a few blocks per tick. Returns how many. */
    private CompletableFuture<Integer> restoreBlueprintBlocks(World campus, List<BlockChange> changes) {
        if (closing || failed) return CompletableFuture.failedFuture(new IllegalStateException("The server is stopping."));
        List<BlockChange> writes = new ArrayList<>(changes.size());
        for (BlockChange change : changes) writes.add(new BlockChange(change.position(), change.after(), change.before()));
        return publisher.applyBlocks(campus, writes).thenApply(done -> writes.size());
    }

    /**
     * The campus now matches the blueprint in memory. Its chunks stay in the saved journal until the world files
     * are saved (see {@link #settle}), so a crash before then cannot hide the old edits that are still on disk.
     */
    private void finishReset(Branch branch, List<String> chunks, int count, CompletableFuture<Integer> result) {
        beginUnsettled(branch);
        for (String chunk : chunks) {
            forgetChunk(branch, chunk);
            branch.unsettledChunks.add(chunk);
        }
        branch.conflicts.clear();
        conflictsChanged(branch);
        branch.resolving.clear();
        persist(branch);
        resetting.remove(branch.entryId);
        refreshWorldPlayers(branch.world);
        result.complete(count);
    }

    private void stopReset(Branch branch, CompletableFuture<Integer> result, Throwable error) {
        resetting.remove(branch.entryId);
        refreshWorldPlayers(branch.world);
        plugin.getLogger().log(Level.WARNING, "Campus reset stopped for " + branch.entryId, error);
        result.completeExceptionally(error);
    }

    public Overview overview(Player player) throws IOException {
        requireAuthenticated(player);
        requireReady();
        long latest = latestRevision();
        Branch branch = ownBranch(player).orElse(null);
        if (branch == null) return new Overview(null, false, latest, 0, null, null);
        Entry entry = store.entry(branch.entryId).orElse(null);
        BlueprintRepository.Summary waiting = null;
        BlueprintRepository.Summary decided = null;
        for (var summary : submissions.summaries()) {
            if (!summary.entryId().equals(branch.entryId)) continue;
            if (waiting == null && summary.status() == BlueprintRepository.Status.PENDING) waiting = summary;
            if (decided == null && (summary.status() == BlueprintRepository.Status.APPROVED || summary.status() == BlueprintRepository.Status.REJECTED)) decided = summary;
        }
        return new Overview(entry, branch.syncedThrough < latest, latest, branch.conflicts.size(), waiting, decided);
    }

    /**
     * Captures the owner's campus as it is right now and compares it with the blueprint. The campus stays
     * editable; later edits are not part of this snapshot.
     */
    public CompletableFuture<Snapshot> snapshot(Player player) {
        requireMainThread();
        requireAuthenticated(player);
        ensureCanCreateBranch();
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You need your own campus first. Choose My Campus to make one."));
        Entry entry = store.entry(branch.entryId).orElseThrow(() -> new IllegalStateException("Your campus record is unavailable. Ask staff for help."));
        requireOwner(player, entry);
        if (isFrozen(entry)) throw new IllegalStateException("Your campus needs staff help before it can be sent.");
        if (drafting()) throw new IllegalStateException("Staff are editing the shared blueprint right now. Try again in a minute.");
        long revision;
        try { revision = latestRevision(); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
        if (branch.syncedThrough < revision) {
            requestSync(branch.entryId, true);
            throw new IllegalStateException("Your campus is getting the newest blueprint update. Try again in a few seconds.");
        }
        if (!branch.conflicts.isEmpty()) throw new IllegalStateException("First choose what to keep where the blueprint changed ("
                + branch.conflicts.size() + " blocks).");
        List<BuildRegion> regions = entry.editableRegions();
        if (!staging.add(entry.id())) throw new IllegalStateException("Your snapshot is already being taken.");
        String author = competition.participantKey(player);
        List<String> chunks = branch.chunks.stream().filter(chunk -> overlaps(regions, chunk)).sorted().toList();
        if (chunks.isEmpty()) {
            staging.remove(entry.id());
            return CompletableFuture.completedFuture(new Snapshot(entry.id(), author, revision, Instant.now(), List.of(), List.of()));
        }
        if (chunks.size() > maximumSnapshotChunks()) {
            staging.remove(entry.id());
            throw new IllegalStateException("Your changes are spread over too much of the campus to check at once. Ask a moderator for help.");
        }
        World source;
        try {
            worlds.ensureEntryWorld(entry);
            source = Bukkit.getWorld(branch.world);
            if (source == null || !source.getUID().equals(branch.worldId)) throw new IllegalStateException("Your campus could not be opened.");
        } catch (RuntimeException exception) {
            staging.remove(entry.id());
            throw exception;
        }
        CompletableFuture<BlueprintStage.Result> running;
        long epoch = blueprintEpoch;
        try { running = BlueprintStage.run(plugin, work, tickets, source, blueprint, chunks, regions, maximumChanges() * 4, () -> editSequence); }
        catch (RuntimeException exception) { staging.remove(entry.id()); throw exception; }
        return running.thenCompose(stage -> arrangeAreas(stage))
                .whenCompleteAsync((arranged, error) -> staging.remove(entry.id()), serverThread)
                .thenApply(arranged -> {
                    if (epoch != blueprintEpoch || branch.syncedThrough != revision) {
                        throw new IllegalStateException("The blueprint changed while your snapshot was being taken. Take a new snapshot.");
                    }
                    pruneAfter(branch, entry, arranged.stage());
                    return new Snapshot(entry.id(), author, revision, Instant.now(), arranged.stage().changes(), arranged.areas());
                });
    }

    private record Arranged(BlueprintStage.Result stage, List<ChangeAreas.Area> areas) { }

    /** Groups the changed blocks into areas on a worker thread, then continues on the server thread. */
    private CompletableFuture<Arranged> arrangeAreas(BlueprintStage.Result stage) {
        return CompletableFuture.supplyAsync(() -> new Arranged(stage, ChangeAreas.of(stage.changes().stream().map(BlockChange::position).toList())), workers)
                .thenApplyAsync(arranged -> arranged, serverThread);
    }

    private void pruneAfter(Branch branch, Entry entry, BlueprintStage.Result stage) {
        try { prune(branch, entry, stage); }
        catch (RuntimeException exception) { plugin.getLogger().log(Level.WARNING, "Could not tidy the changed-area journal after a snapshot.", exception); }
    }

    /** Forgets chunks that matched the blueprint in the snapshot and were not edited since it was taken. */
    private void prune(Branch branch, Entry entry, BlueprintStage.Result stage) {
        if (branches.get(branch.entryId) != branch) return;
        boolean changed = false;
        for (String chunk : List.copyOf(branch.chunks)) {
            boolean outside = !overlaps(entry.editableRegions(), chunk);
            boolean clean = stage.cleanChunks().contains(chunk) && lastEditNear(branch, chunk) <= stage.sequence();
            if (!outside && !clean) continue;
            forgetChunk(branch, chunk);
            changed = true;
        }
        if (changed) persist(branch);
    }

    /** The newest edit in the chunk or any chunk next to it, since an edit can spread to neighbors. */
    private static long lastEditNear(Branch branch, String chunk) {
        int[] at = chunkOf(chunk);
        long newest = 0;
        for (int x = at[0] - 1; x <= at[0] + 1; x++) {
            for (int z = at[1] - 1; z <= at[1] + 1; z++) newest = Math.max(newest, branch.lastEdit.getOrDefault(ChunkTickets.key(x, z), 0L));
        }
        return newest;
    }

    /** Removes a chunk from the changed-area journal in memory, with the bookkeeping that points at it. */
    private static void forgetChunk(Branch branch, String chunk) {
        branch.chunks.remove(chunk);
        int[] at = chunkOf(chunk);
        branch.lastEdit.remove(ChunkTickets.key(at[0], at[1]));
        for (int x = at[0] - 1; x <= at[0] + 1; x++) {
            for (int z = at[1] - 1; z <= at[1] + 1; z++) branch.centers.remove(ChunkTickets.key(x, z));
        }
    }

    private static int[] chunkOf(String chunk) {
        int comma = chunk.indexOf(',');
        return new int[]{Integer.parseInt(chunk.substring(0, comma)), Integer.parseInt(chunk.substring(comma + 1))};
    }

    /** Sends the chosen areas of a snapshot for review, replacing any request that is still waiting. */
    public BlueprintRepository.Submission send(Player player, Snapshot snapshot, Set<Integer> areaIndexes, String title) throws IOException {
        requireMainThread();
        requireAuthenticated(player);
        ensureCanCreateBranch();
        Branch branch = branches.get(snapshot.entryId());
        Entry entry = store.entry(snapshot.entryId()).orElseThrow(() -> new IllegalStateException("Your campus record is unavailable."));
        requireOwner(player, entry);
        if (branch == null || !competition.participantKey(player).equals(snapshot.author())) throw new SecurityException("Only the campus owner can send this snapshot.");
        if (isFrozen(entry)) throw new IllegalStateException("Your campus needs staff help before it can be sent.");
        if (snapshot.takenAt().plus(SNAPSHOT_LIFETIME).isBefore(Instant.now())) throw new IllegalStateException("That snapshot is too old. Take a new one.");
        if (snapshot.revision() != latestRevision() || branch.syncedThrough != snapshot.revision()) {
            throw new IllegalStateException("The blueprint was updated after your snapshot. Take a new snapshot so it includes the update.");
        }
        if (!branch.conflicts.isEmpty()) throw new IllegalStateException("First choose what to keep where the blueprint changed.");
        Set<BlockPosition> chosen = new HashSet<>();
        for (int index : areaIndexes) {
            if (index < 0 || index >= snapshot.areas().size()) throw new IllegalArgumentException("Choose areas from your snapshot.");
            chosen.addAll(snapshot.areas().get(index).positions());
        }
        List<BlockChange> changes = snapshot.changes().stream().filter(change -> chosen.contains(change.position())).toList();
        if (changes.isEmpty()) throw new IllegalArgumentException("Choose at least one area to send.");
        if (changes.size() > maximumChanges()) {
            throw new IllegalArgumentException("That is " + changes.size() + " changed blocks; one request can hold " + maximumChanges() + ". Choose fewer areas.");
        }
        String name = title == null || title.isBlank() ? (entry.title().isBlank() ? "My campus build" : entry.title()) : title;
        var submission = new BlueprintRepository.Submission(UUID.randomUUID(), entry.id(), snapshot.author(), cleanText(name, Entry.MAX_TITLE_LENGTH),
                Long.toString(snapshot.revision()), Instant.now(), BlueprintRepository.Status.PENDING, "", "", changes);
        List<BlueprintRepository.Summary> replaced = submissions.summaries().stream()
                .filter(summary -> summary.entryId().equals(entry.id()) && summary.status() == BlueprintRepository.Status.PENDING).toList();
        // The request is waiting in memory at once and reaches the disk in the background; the old ones are withdrawn once it is safe.
        submissions.createLater(submission).whenCompleteAsync((saved, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.WARNING, "A blueprint request could not be saved.", unwrap(error));
                player.sendMessage(Component.text("Your request could not be saved, so it was not sent. Please send it again.", NamedTextColor.RED));
                return;
            }
            workers.execute(() -> reviews.prepareAreas(submission));
            for (var old : replaced) decide(old, BlueprintRepository.Status.WITHDRAWN, snapshot.author(), "Replaced by a newer snapshot");
        }, serverThread);
        return submission;
    }

    public boolean cancel(Player player) throws IOException {
        requireMainThread();
        requireAuthenticated(player);
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You need your own campus first."));
        return withdraw(player, store.entry(branch.entryId).orElseThrow());
    }

    public boolean withdraw(Player player, Entry entry) throws IOException {
        requireMainThread();
        requireOwner(player, entry);
        ensureCanCreateBranch();
        boolean any = false;
        for (var summary : submissions.summaries()) {
            if (!summary.entryId().equals(entry.id()) || summary.status() != BlueprintRepository.Status.PENDING) continue;
            decide(summary, BlueprintRepository.Status.WITHDRAWN, competition.participantKey(player), "Cancelled by the owner");
            any = true;
        }
        return any;
    }

    /** Lists unresolved conflicts with the owner's current block; conflicts the owner already matched are cleared. */
    public List<CampusConflict> conflicts(Player player) throws IOException {
        requireMainThread();
        requireAuthenticated(player);
        requireReady();
        Branch branch = ownBranch(player).orElse(null);
        if (branch == null || branch.conflicts.isEmpty()) return List.of();
        World world = openCampus(branch);
        var campus = new BukkitBlueprintBlocks(world);
        List<CampusConflict> result = new ArrayList<>();
        List<BlockPosition> matched = new ArrayList<>();
        int examined = 0;
        for (BlockChange conflict : branch.conflicts.values()) {
            if (++examined > CONFLICT_BATCH) break;
            BlockPosition position = conflict.position();
            if (branch.resolving.contains(position)) continue;
            if (!world.isChunkLoaded(position.blockX() >> 4, position.blockZ() >> 4)) {
                result.add(new CampusConflict(position, conflict.before(), conflict.after()));
                continue;
            }
            BlockSnapshot mine = campus.read(position);
            if (mine.equals(conflict.after())) matched.add(position);
            else result.add(new CampusConflict(position, mine, conflict.after()));
        }
        if (matched.isEmpty()) return List.copyOf(result);
        matched.forEach(branch.conflicts::remove);
        conflictsChanged(branch);
        persist(branch);
        return List.copyOf(result);
    }

    /**
     * Keeps the owner's blocks, or replaces them with the blueprint's, at the chosen conflicts. Keeping is
     * instant. Replacing writes the blueprint's blocks a few per tick while the campus is held still, and a
     * conflict only counts as decided once its block is written; a failure is reported in chat.
     */
    public int resolve(Player player, Collection<BlockPosition> positions, boolean keepMine) throws IOException {
        requireMainThread();
        requireAuthenticated(player);
        ensureCanCreateBranch();
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You need your own campus first."));
        Entry entry = store.entry(branch.entryId).orElseThrow();
        requireOwner(player, entry);
        if (isFrozen(entry)) throw new IllegalStateException("Your campus is busy. Try again in a moment.");
        List<BlockPosition> chosen = new ArrayList<>();
        for (BlockPosition position : positions) {
            if (branch.conflicts.containsKey(position) && !branch.resolving.contains(position)) chosen.add(position);
        }
        if (chosen.isEmpty()) return 0;
        if (keepMine) {
            chosen.forEach(branch.conflicts::remove);
            conflictsChanged(branch);
            persist(branch);
            return chosen.size();
        }
        List<BlockChange> writes = chosen.stream().map(branch.conflicts::get).toList();
        World world = openCampus(branch);
        busyCampuses.add(branch.entryId);
        branch.resolving.addAll(chosen);
        publisher.applyBlocks(world, writes).whenCompleteAsync((done, error) -> finishResolve(player, branch, chosen, error), serverThread);
        return chosen.size();
    }

    private void finishResolve(Player player, Branch branch, List<BlockPosition> chosen, Throwable error) {
        busyCampuses.remove(branch.entryId);
        branch.resolving.removeAll(chosen);
        if (error != null) {
            plugin.getLogger().log(Level.WARNING, "Could not apply the blueprint's blocks to campus " + branch.entryId, unwrap(error));
            player.sendMessage(Component.text("Some blocks could not be changed, so nothing was decided there. Try again.", NamedTextColor.RED));
            return;
        }
        beginUnsettled(branch);
        chosen.forEach(branch.conflicts::remove);
        conflictsChanged(branch);
        persist(branch);
    }

    /** Moves the owner into their campus, next to a block. */
    public void goTo(Player player, BlockPosition position) { goTo(player, position, arrived -> { }); }

    /**
     * Travel is asynchronous: when the player is not yet in their campus, the walk to the block continues once they
     * arrive. {@code done} learns on the server thread whether they got there.
     */
    public void goTo(Player player, BlockPosition position, java.util.function.Consumer<Boolean> done) {
        requireAuthenticated(player);
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You need your own campus first."));
        if (player.getWorld().getName().equals(branch.world)) {
            competition.visitChangedBlock(player, position);
            done.accept(true);
            return;
        }
        boolean started = competition.home(player, arrived -> {
            if (!arrived || !player.getWorld().getName().equals(branch.world)) {
                player.sendMessage(Component.text("Your campus is opening. Try again in a moment.", NamedTextColor.YELLOW));
                done.accept(false);
                return;
            }
            competition.visitChangedBlock(player, position);
            done.accept(true);
        });
        if (!started) throw new IllegalStateException("Your campus is opening. Try again in a moment.");
    }

    /** The owner's campus world when the player is standing in it. */
    public Optional<World> campusWorld(Player player) {
        return ownBranch(player).map(branch -> Bukkit.getWorld(branch.world)).filter(world -> world.equals(player.getWorld()));
    }

    /** Only include updates already applied to this player's campus; completion never reads a packet. */
    List<String> newsVersions(Player player, String prefix) {
        if (!ready()) return List.of();
        long syncedThrough = ownBranch(player).map(branch -> branch.syncedThrough).orElse(0L);
        return java.util.stream.LongStream.iterate(syncedThrough, number -> number > 0, number -> number - 1)
                .filter(approvals::containsKey).mapToObj(Long::toString)
                .filter(number -> number.startsWith(prefix)).limit(25).toList();
    }

    public void visitChanges(Player player, Long requested) throws IOException {
        requireReady();
        requireAuthenticated(player);
        Branch branch = ownBranch(player).orElseThrow(() -> new IllegalStateException("You need your own campus first."));
        Entry entry = store.entry(branch.entryId).orElseThrow();
        long number = requested == null ? branch.syncedThrough : requested;
        if (number < 1 || number > branch.syncedThrough || !approvals.containsKey(number)) throw new IllegalArgumentException("There is no blueprint update to show yet.");
        List<BuildRegion> regions = entry.editableRegions();
        packet(number).thenApplyAsync(changes -> {
            List<BlockPosition> positions = changes.stream().map(BlockChange::position).filter(position -> editable(regions, position)).toList();
            return new ShownUpdate(positions, positions.isEmpty() ? List.of() : ChangeAreas.of(positions));
        }, workers).thenAcceptAsync(shown -> showUpdate(player, number, shown), serverThread).exceptionally(error -> {
            plugin.getLogger().log(Level.WARNING, "Could not show blueprint update " + number, unwrap(error));
            serverThread.execute(() -> player.sendMessage(Component.text("That update could not be shown right now.", NamedTextColor.RED)));
            return null;
        });
    }

    private record ShownUpdate(List<BlockPosition> positions, List<ChangeAreas.Area> areas) { }

    private void showUpdate(Player player, long number, ShownUpdate shown) {
        if (!player.isOnline()) return;
        if (shown.positions().isEmpty()) { player.sendMessage("Blueprint update #" + number + " did not change anything inside your campus."); return; }
        try { goTo(player, shown.areas().getFirst().center(), arrived -> { if (arrived && player.isOnline()) drawUpdate(player, number, shown); }); }
        catch (RuntimeException exception) { player.sendMessage(Component.text(exception.getMessage(), NamedTextColor.RED)); }
    }

    private void drawUpdate(Player player, long number, ShownUpdate shown) {
        List<ChangeAreas.Area> areas = shown.areas();
        List<BlueprintOutlines.Box> boxes = areas.stream().map(area -> BlueprintOutlines.Box.around(area, BlueprintOutlines.Tone.UPDATE)).toList();
        outlines.show(player, player.getWorld(), boxes, Duration.ofMinutes(2));
        player.sendMessage(InstructionText.text("Blue boxes show what blueprint update #" + number + " changed in your campus ("
                + shown.positions().size() + " blocks in " + areas.size() + (areas.size() == 1 ? " area)." : " areas)."), NamedTextColor.AQUA));
    }

    // ---------------------------------------------------------------- automatic updates

    private long latestKnown() { return approvals.size(); }

    /**
     * Queues the campuses that are open (somebody is inside, or the owner is online) and behind the blueprint. Every
     * other campus catches up when it is opened or entered, or when its owner signs in or asks for the newest update.
     */
    private void enqueueBehind() {
        long latest = latestKnown();
        Set<String> owners = onlineOwners();
        for (Branch branch : branches.values()) {
            if (branch.syncedThrough >= latest) continue;
            World world = Bukkit.getWorld(branch.world);
            if (world != null && (owners.contains(branch.owner) || !world.getPlayers().isEmpty())) syncQueue.add(branch.entryId);
        }
    }

    private Set<String> onlineOwners() {
        Set<String> keys = new HashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) if (competition.isAuthenticated(player)) keys.add(competition.participantKey(player));
        return keys;
    }

    /** Asks for a campus to be brought up to date. {@code urgent} (the owner is waiting) jumps the queue and may open the campus. */
    private void requestSync(UUID entryId, boolean urgent) {
        if (!initialized || failed || closing) return;
        Branch branch = branches.get(entryId);
        if (branch == null || branch.syncedThrough >= latestKnown()) return;
        if (!urgent) { syncQueue.add(entryId); return; }
        this.urgent.add(entryId);
        syncQueue.remove(entryId);
        syncQueue.addFirst(entryId);
    }

    private void autoSync() {
        // Students cannot send while staff edits are unsaved, so idle edits save themselves.
        if (!draft.isEmpty() && !committingDraft && !busy && initialized && !failed && !closing
                && System.nanoTime() - lastDraftEdit > DRAFT_IDLE_NANOS) commitDraft();
        if (!initialized || failed || closing) return;
        settleOne();
        startNextSync();
    }

    private void startNextSync() {
        if (busy || syncRunning || !initialized || failed || closing) return;
        while (!syncQueue.isEmpty()) {
            if (beginSync(syncQueue.removeFirst())) return;
        }
    }

    /** Starts bringing one campus up by one update. Returns false when there was nothing to do for it. */
    private boolean beginSync(UUID id) {
        Branch branch = branches.get(id);
        Entry entry = store.entry(id).orElse(null);
        boolean wanted = urgent.remove(id);
        if (entry == null || branch == null || branch.syncedThrough >= latestKnown() || isFrozen(entry)) return false;
        if (!wanted && Bukkit.getWorld(branch.world) == null) return false;
        long number = branch.syncedThrough + 1;
        Approval approval = approvals.get(number);
        World world;
        try {
            if (approval == null) throw new IOException("Missing blueprint update " + number);
            requireCanonicalOwner(entry, branch.owner);
            world = openCampus(branch);
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().log(Level.WARNING, "Automatic blueprint update stopped for campus " + id + "; it is retried at the next update or sign in.", exception);
            return false;
        }
        syncRunning = true;
        busyCampuses.add(id);
        syncUpdate(branch, entry, world, number, approval).whenCompleteAsync((newConflicts, error) -> syncEnded(branch, number, newConflicts, error), serverThread);
        return true;
    }

    /** Reads the update off the server thread, then merges it into the campus a few blocks per tick. */
    private CompletableFuture<Boolean> syncUpdate(Branch branch, Entry entry, World world, long number, Approval approval) {
        List<BuildRegion> regions = List.copyOf(entry.editableRegions());
        return packet(number)
                .thenApplyAsync(packet -> packet.stream().filter(change -> editable(regions, change.position())).toList(), workers)
                .thenComposeAsync(changes -> mergeUpdate(branch, world, number, approval, changes), serverThread);
    }

    private CompletableFuture<Boolean> mergeUpdate(Branch branch, World world, long number, Approval approval, List<BlockChange> changes) {
        if (closing || failed || branches.get(branch.entryId) != branch || branch.syncedThrough != number - 1 || !world.getUID().equals(branch.worldId)) {
            return CompletableFuture.failedFuture(new IllegalStateException("The campus changed while it was being updated."));
        }
        ChunkHold hold = new ChunkHold(tickets, world);
        var campus = new BukkitBlueprintBlocks(world);
        var scan = new BudgetedMerge.UpdateScan(changes, campus, approval.entryId().equals(branch.entryId), hold);
        return work.submit(new BlockJobs.ScanAndApply<>(scan, finished -> finished.update().writes(), campus, hold::close))
                .thenApply(done -> adopt(branch, number, changes, scan));
    }

    /** Records the merged update in memory and queues the journal. Returns whether it left new conflicts. */
    private boolean adopt(Branch branch, long number, List<BlockChange> changes, BudgetedMerge.UpdateScan scan) {
        var update = scan.update();
        beginUnsettled(branch);
        Set<BlockPosition> added = new HashSet<>();
        for (BlockChange conflict : update.conflicts()) added.add(conflict.position());
        for (BlockChange change : changes) if (!added.contains(change.position())) branch.conflicts.remove(change.position());
        for (BlockChange conflict : update.conflicts()) branch.conflicts.put(conflict.position(), conflict);
        conflictsChanged(branch);
        long sequence = ++editSequence;
        for (BlockPosition position : scan.unmatched()) noteDifference(branch, position, sequence);
        branch.syncedThrough = number;
        persist(branch);
        return !added.isEmpty();
    }

    /** A block the campus still shows differently from the update belongs to a chunk the changed-area journal must list. */
    private static void noteDifference(Branch branch, BlockPosition position, long sequence) {
        int chunkX = position.blockX() >> 4;
        int chunkZ = position.blockZ() >> 4;
        if (branch.lastEdit.put(ChunkTickets.key(chunkX, chunkZ), sequence) == null) branch.chunks.add(chunkX + "," + chunkZ);
    }

    private void syncEnded(Branch branch, long number, Boolean newConflicts, Throwable error) {
        syncRunning = false;
        busyCampuses.remove(branch.entryId);
        if (error != null) {
            plugin.getLogger().log(Level.WARNING, "Automatic blueprint update stopped for campus " + branch.entryId
                    + "; it is retried at the next update or sign in.", unwrap(error));
        } else {
            if (branch.syncedThrough < latestKnown()) syncQueue.add(branch.entryId);
            notifyOwners(branch, number, newConflicts);
        }
        if (plugin.isEnabled() && !syncQueue.isEmpty()) Bukkit.getScheduler().runTask(plugin, this::startNextSync);
    }

    private void notifyOwners(Branch branch, long number, boolean newConflicts) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!isOwnerOnline(player, branch)) continue;
            try {
                if (newConflicts) conflictNotice(player, branch.conflicts.size());
                else if (number == latestKnown()) deliverNotices(player, branch);
            } catch (IOException exception) { plugin.getLogger().log(Level.WARNING, "Could not save a blueprint notice receipt.", exception); }
        }
    }

    // ---------------------------------------------------------------- saving the journal

    /**
     * What may be written to a campus's journal. Work that is only in memory (an update or a reset applied to the
     * campus, a conflict decided) is not known to be in the saved world files until the world is saved, so until then
     * the journal keeps the older answer: the update is still owed, the reset chunks and decided conflicts still
     * listed. A crash then repeats work instead of losing it.
     */
    private BranchState stateOf(Branch branch) {
        boolean settled = branch.settleAfter == 0;
        long synced = settled ? branch.syncedThrough : branch.durableThrough;
        if (branch.snapshotDirty) rebuildConflictSnapshot(branch);
        List<String> chunks = new ArrayList<>(branch.chunks.size() + branch.unsettledChunks.size());
        chunks.addAll(branch.chunks);
        if (!settled) for (String chunk : branch.unsettledChunks) if (!branch.chunks.contains(chunk)) chunks.add(chunk);
        return new BranchState(branch, Math.min(branch.notifiedThrough, synced), synced, branch.seenDecision, chunks,
                branch.conflictsVersion, branch.conflictSnapshot);
    }

    private void rebuildConflictSnapshot(Branch branch) {
        Map<BlockPosition, BlockChange> merged = new TreeMap<>();
        if (branch.settleAfter != 0 && branch.durableConflicts != null) merged.putAll(branch.durableConflicts);
        merged.putAll(branch.conflicts);
        branch.conflictSnapshot = List.copyOf(merged.values());
        branch.conflictsVersion++;
        branch.snapshotDirty = false;
    }

    private void conflictsChanged(Branch branch) { branch.snapshotDirty = true; }

    /** Queues the campus's journal for the background writer; only the newest state of a campus is ever written. */
    private void persist(Branch branch) { branchWriter.submit(branch.entryId, stateOf(branch)); }

    /** Call before changing campus blocks or conflicts that the saved world files do not have yet. */
    private void beginUnsettled(Branch branch) {
        if (branch.settleAfter == 0) branch.durableConflicts = new TreeMap<>(branch.conflicts);
        long deadline = System.nanoTime() + SETTLE_NANOS;
        branch.settleAfter = deadline == 0 ? 1 : deadline;
        branch.snapshotDirty = true;
        unsettled.add(branch.entryId);
    }

    /** One idle campus per pass gets its world saved, after which its journal may record everything it has done. */
    private void settleOne() {
        if (unsettled.isEmpty()) return;
        long now = System.nanoTime();
        Branch due = null;
        List<UUID> gone = new ArrayList<>();
        for (UUID id : unsettled) {
            Branch candidate = branches.get(id);
            if (candidate == null) { gone.add(id); continue; }
            if (now - candidate.settleAfter < 0 || busyCampuses.contains(id) || resetting.contains(id)) continue;
            due = candidate;
            break;
        }
        unsettled.removeAll(gone);
        if (due != null) settle(due);
    }

    private void settle(Branch branch) {
        World world = Bukkit.getWorld(branch.world);
        if (world != null && !world.getUID().equals(branch.worldId)) return;
        if (world != null) world.save(false);
        markSettled(branch);
        persist(branch);
    }

    private void markSettled(Branch branch) {
        branch.durableThrough = branch.syncedThrough;
        branch.unsettledChunks.clear();
        branch.durableConflicts = null;
        branch.settleAfter = 0;
        branch.snapshotDirty = true;
        unsettled.remove(branch.entryId);
    }

    /** Writes one campus journal. Runs on the writer thread (and once, directly, when a campus is registered). */
    private void writeBranch(BranchState state) throws IOException {
        Branch branch = state.branch();
        Properties values = new Properties();
        values.setProperty("entry", branch.entryId.toString());
        values.setProperty("owner", branch.owner);
        values.setProperty("world", branch.world);
        values.setProperty("worldId", branch.worldId.toString());
        values.setProperty("bounds", branch.bounds);
        if (branch.legacyBaseline != null) values.setProperty("baseline", branch.legacyBaseline);
        values.setProperty("notifiedThrough", Long.toString(state.notifiedThrough()));
        values.setProperty("syncedThrough", Long.toString(state.syncedThrough()));
        values.setProperty("seenDecision", state.seenDecision());
        values.setProperty("chunks", String.join(";", state.chunks().stream().sorted().toList()));
        values.setProperty("conflicts", Integer.toString(state.conflicts().size()));
        boolean rewrite = state.conflictsVersion() != branch.writtenConflictsVersion;
        String file = branch.conflictFile;
        String digest = branch.conflictDigest;
        if (rewrite) {
            file = null;
            digest = null;
            if (!state.conflicts().isEmpty()) {
                byte[] encoded = BlueprintRepository.encode(state.conflicts(), CONFLICT_LIMIT);
                file = branch.entryId + ".conflicts-" + UUID.randomUUID() + ".bin";
                BlueprintFiles.atomicWrite(folder.resolve("branches").resolve(file), encoded);
                digest = BlueprintFiles.digest(encoded);
            }
        }
        if (file != null) {
            values.setProperty("conflictsFile", file);
            values.setProperty("conflictsSha256", digest);
        }
        BlueprintFiles.writeProperties(branchFile(branch.entryId), values);
        if (!rewrite) return;
        String previous = branch.conflictFile;
        branch.conflictFile = file;
        branch.conflictDigest = digest;
        branch.writtenConflictsVersion = state.conflictsVersion();
        if (previous != null && !previous.equals(file)) Files.deleteIfExists(folder.resolve("branches").resolve(previous));
    }

    /** The journal could not be written even after retries: stop editing, as before. */
    private void journalFailed(UUID entryId, IOException exception) {
        Runnable stop = () -> {
            Branch branch = branches.get(entryId);
            if (branch != null) failedWorlds.add(branch.world);
            failClosed("Campus editing was stopped because the changed-area journal could not be saved.", exception);
        };
        if (Bukkit.isPrimaryThread()) stop.run();
        else if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, stop);
    }

    private World openCampus(Branch branch) throws IOException {
        Entry entry = store.entry(branch.entryId).orElseThrow(() -> new IOException("Campus entry is missing."));
        if (Bukkit.getWorld(branch.world) == null) {
            BlueprintWorldFiles.validateWorld(BlueprintWorldFiles.worldFolder(plugin, branch.world));
            worlds.ensureEntryWorld(entry);
        }
        World world = Bukkit.getWorld(branch.world);
        if (world == null || !world.getUID().equals(branch.worldId)) throw new IOException("Saved campus world identity mismatch.");
        return world;
    }

    private boolean isOwnerOnline(Player player, Branch branch) {
        return competition.isAuthenticated(player) && competition.participantKey(player).equals(branch.owner);
    }

    private void conflictNotice(Player player, int count) {
        org.thehill.hill175.ui.BedrockChat.send(player, InstructionText.text("The shared blueprint changed " + count + (count == 1 ? " block" : " blocks")
                        + " that you also changed. You decide which version stays. ", NamedTextColor.LIGHT_PURPLE)
                .append(Component.text("[Choose What to Keep]", NamedTextColor.GOLD).decorate(TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.runCommand("/blueprint fix"))), "Blueprint changes");
    }

    public void onAdmission(Player player) {
        if (!initialized || failed || closing) return;
        for (Branch branch : branches.values()) {
            if (!isOwnerOnline(player, branch)) continue;
            try {
                deliverNotices(player, branch);
                decisionNotice(player, branch);
            } catch (IOException exception) { plugin.getLogger().log(Level.WARNING, "Could not save a blueprint notice receipt.", exception); }
            if (!branch.conflicts.isEmpty()) conflictNotice(player, branch.conflicts.size());
            requestSync(branch.entryId, false);
        }
    }

    private void deliverNotices(Player player, Branch branch) throws IOException {
        if (branch.notifiedThrough >= branch.syncedThrough) return;
        long updates = branch.syncedThrough - branch.notifiedThrough;
        org.thehill.hill175.ui.BedrockChat.send(player, InstructionText.text((updates == 1 ? "The shared blueprint was updated" : "The shared blueprint got " + updates + " updates")
                        + " and your campus already has the changes. ", NamedTextColor.AQUA)
                .append(Component.text("[Show Me]", NamedTextColor.GREEN).decorate(TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.runCommand("/blueprint news"))), "Blueprint updates");
        branch.notifiedThrough = branch.syncedThrough;
        persist(branch);
    }

    private void decisionNotice(Player player, Branch branch) throws IOException {
        var latest = submissions.summaries().stream().filter(summary -> summary.entryId().equals(branch.entryId)
                && (summary.status() == BlueprintRepository.Status.APPROVED || summary.status() == BlueprintRepository.Status.REJECTED)).findFirst();
        if (latest.isEmpty() || latest.get().id().toString().equals(branch.seenDecision)) return;
        player.sendMessage(decisionText(latest.get().title(), latest.get().status(), latest.get().reason()));
        branch.seenDecision = latest.get().id().toString();
        persist(branch);
    }

    private static Component decisionText(String title, BlueprintRepository.Status status, String reason) {
        if (status == BlueprintRepository.Status.APPROVED) {
            return Component.text("Your build \"" + title + "\" was approved and is now part of the shared blueprint!", NamedTextColor.GREEN);
        }
        return Component.text("A moderator sent back \"" + title + "\": " + reason
                + " Keep building and send it again when you are ready.", NamedTextColor.YELLOW);
    }

    // ---------------------------------------------------------------- review and approval

    /**
     * Merges a waiting request into the shared blueprint. Reading, checking, copying and saving run off the server
     * thread or a few blocks per tick; the reviewer gets progress and the result in chat, and the blueprint stays
     * frozen until it is done.
     */
    public void approve(CommandSender reviewer, UUID submissionId, ConflictChoice choice) throws IOException {
        requireMainThread();
        requireReviewer(reviewer);
        ensureCanCreateBranch();
        if (drafting()) throw new IllegalStateException("Staff blueprint edits are not saved yet. Save them first.");
        BlueprintRepository.Summary waiting = requireWaiting(submissionId);
        String actor = actor(reviewer);
        runStaff(reviewer, "Approving \"" + waiting.title() + "\"",
                () -> publisher.approve(actor, submissionId, choice, line -> tell(reviewer, NamedTextColor.GRAY, line)))
                .thenAccept(published -> {
                    tell(reviewer, NamedTextColor.GREEN, "Approved \"" + waiting.title() + "\" as blueprint update #" + published.number()
                            + ". Recovery snapshot " + published.backup() + ".");
                    notifyAuthor(waiting, decisionText(waiting.title(), BlueprintRepository.Status.APPROVED, ""));
                });
    }

    private BlueprintRepository.Summary requireWaiting(UUID submissionId) throws IOException {
        BlueprintRepository.Summary summary = submissions.summaries().stream().filter(candidate -> candidate.id().equals(submissionId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("That request no longer exists."));
        if (summary.status() != BlueprintRepository.Status.PENDING) throw new IllegalStateException("This request is already decided.");
        return summary;
    }

    private void recoverMerge() throws IOException {
        Path transaction = folder.resolve("merge.properties");
        if (!Files.exists(transaction)) return;
        Properties journal = BlueprintFiles.readProperties(transaction);
        UUID submissionId = UUID.fromString(journal.getProperty("submission"));
        var submission = submissions.read(submissionId);
        if (submission.status() == BlueprintRepository.Status.APPROVED) {
            if (latestRevision() != Long.parseLong(journal.getProperty("newRevision"))) throw new IOException("Approved revision does not match its transaction.");
            prepareTemplate(plugin);
            BlueprintPublisher.completeJournal(folder, submissionId);
            return;
        }
        if (submission.status() != BlueprintRepository.Status.PENDING) throw new IOException("Ambiguous interrupted merge decision.");
        Path rollback = folder.resolve("merge-rollback.bin");
        if (!BlueprintFiles.digest(rollback).equals(journal.getProperty("rollbackSha256"))) throw new IOException("Merge rollback checksum mismatch.");
        BlueprintMerge.rollback(BlueprintRepository.decode(Files.readAllBytes(rollback)), new BukkitBlueprintBlocks(blueprint));
        blueprint.save(true);
        Properties current = BlueprintFiles.readProperties(folder.resolve("current.properties"));
        current.setProperty("revision", journal.getProperty("previousRevision"));
        current.setProperty("export", journal.getProperty("previousExport"));
        BlueprintFiles.writeProperties(folder.resolve("current.properties"), current);
        latestRevision = -1;
        prepareTemplate(plugin);
        String retained = "merge-recovered-" + submissionId + "-" + UUID.randomUUID();
        BlueprintFiles.atomicWrite(folder.resolve(retained + ".bin"), Files.readAllBytes(rollback));
        BlueprintFiles.move(transaction, folder.resolve(retained + ".properties"));
        plugin.getLogger().warning("Rolled back interrupted blueprint merge " + submissionId + "; the request is still waiting for review.");
    }

    private void loadApprovals() throws IOException {
        for (var summary : submissions.summaries()) {
            if (summary.status() != BlueprintRepository.Status.APPROVED) continue;
            var journal = BlueprintFiles.readProperties(folder.resolve("merge-complete-" + summary.id() + ".properties"));
            long number = Long.parseLong(journal.getProperty("newRevision"));
            if (!summary.id().toString().equals(journal.getProperty("submission")) || number < 1
                    || approvals.put(number, new Approval(summary.id(), summary.entryId())) != null) throw new IOException("Invalid approval history.");
        }
        if (approvals.size() != latestRevision()) throw new IOException("Incomplete approval history.");
    }

    /** The packet of one update, read, checksummed and decoded on a worker thread; two callers share one read. */
    private CompletableFuture<List<BlockChange>> packet(long number) {
        Approval approval = approvals.get(number);
        if (approval == null) return CompletableFuture.failedFuture(new IOException("Missing blueprint update " + number));
        UUID submission = approval.submission();
        return packets.get(number, () -> readPacket(number, submission));
    }

    private List<BlockChange> readPacket(long number, UUID submission) throws IOException {
        Properties journal = BlueprintFiles.readProperties(folder.resolve("merge-complete-" + submission + ".properties"));
        Path file = folder.resolve("merge-complete-" + submission + ".bin");
        byte[] bytes = Files.readAllBytes(file);
        if (!BlueprintFiles.digest(bytes).equals(journal.getProperty("rollbackSha256"))) throw new IOException("Blueprint update " + number + " checksum mismatch.");
        return BlueprintRepository.decode(bytes);
    }

    public void reject(CommandSender reviewer, UUID submissionId, String reason) throws IOException {
        requireMainThread();
        requireReviewer(reviewer);
        ensureCanCreateBranch();
        String cleaned = cleanText(reason, 500);
        BlueprintRepository.Summary waiting = requireWaiting(submissionId);
        decide(waiting, BlueprintRepository.Status.REJECTED, actor(reviewer), cleaned);
        notifyAuthor(waiting, decisionText(waiting.title(), BlueprintRepository.Status.REJECTED, cleaned));
    }

    /** The decision is visible at once and reaches the disk in order in the background; a failed write puts the request back to waiting. */
    private void decide(BlueprintRepository.Summary waiting, BlueprintRepository.Status status, String actor, String reason) {
        submissions.decideLater(waiting.id(), status, actor, reason).whenCompleteAsync((decided, error) -> {
            if (error != null) plugin.getLogger().log(Level.WARNING, "A blueprint decision could not be saved; the request is waiting again.", unwrap(error));
        }, serverThread);
        reviews.proposalDecided(waiting.id());
    }

    private void requirePending(BlueprintRepository.Submission submission) {
        if (submission.status() != BlueprintRepository.Status.PENDING) throw new IllegalStateException("This request is already decided.");
        Entry entry = store.entry(submission.entryId()).orElseThrow(() -> new IllegalStateException("The campus that sent this request no longer exists."));
        for (BlockChange change : submission.changes()) {
            if (!editable(entry, change.position())) throw new IllegalStateException("This request changes blocks outside its campus bounds.");
        }
    }

    // ---------------------------------------------------------------- access

    public void requireAuthenticated(CommandSender sender) {
        if (sender instanceof Player player && !competition.isAuthenticated(player)) throw new SecurityException("Sign in before using the blueprint.");
    }

    public void requireReviewer(CommandSender sender) {
        requireAuthenticated(sender);
        if (!sender.hasPermission(reviewPermission())) throw new SecurityException("You do not have permission to review blueprint requests.");
    }

    public void requireBackupOperator(CommandSender sender) {
        requireAuthenticated(sender);
        if (!sender.hasPermission(plugin.getConfig().getString("blueprint.backup-permission", "hill175.blueprint.backup"))) {
            throw new SecurityException("You do not have permission for blueprint recovery snapshots.");
        }
    }

    public void requireOwner(Player player, Entry entry) {
        requireAuthenticated(player);
        String author = competition.participantKey(player);
        requireCanonicalOwner(entry, author);
        Branch branch = branches.get(entry.id());
        if (branch != null && !branch.owner.equals(author)) throw new SecurityException("This campus belongs to another owner.");
    }

    private void requireCanonicalOwner(Entry entry, String author) {
        if (entry == null || store.entry(entry.id()).orElse(null) != entry || !entry.members().equals(Set.of(author))) {
            throw new SecurityException("Only the campus owner can do this. Guests can help build, and the owner sends the build.");
        }
    }

    private Optional<Branch> ownBranch(Player player) {
        if (!competition.isAuthenticated(player)) return Optional.empty();
        String key = competition.participantKey(player);
        return branches.values().stream().filter(branch -> branch.owner.equals(key)
                && store.entry(branch.entryId).filter(entry -> validBranch(entry, branch)).isPresent()).findFirst();
    }

    public boolean maySee(CommandSender sender, BlueprintRepository.Summary summary) {
        if (sender instanceof Player player) {
            if (!competition.isAuthenticated(player)) return false;
            if (sender.hasPermission(reviewPermission())) return true;
            String author = competition.participantKey(player);
            return author.equals(summary.author()) && store.entry(summary.entryId()).map(entry -> entry.members().equals(Set.of(author))).orElse(false);
        }
        return sender.hasPermission(reviewPermission());
    }

    public List<String> allowedActions(CommandSender sender) {
        if (sender instanceof Player player && !competition.isAuthenticated(player)) return List.of();
        List<String> actions = new ArrayList<>(List.of("menu", "visit", "news", "history", "help"));
        if (sender instanceof Player player && ownBranch(player).isPresent()) actions.addAll(List.of("send", "fix", "cancel"));
        if (sender.hasPermission(reviewPermission())) actions.addAll(List.of("review", "edit", "save", "approve", "reject"));
        if (sender.hasPermission(plugin.getConfig().getString("blueprint.backup-permission", "hill175.blueprint.backup"))) actions.addAll(List.of("backup", "backups"));
        return List.copyOf(actions);
    }

    /**
     * Saves the blueprint on the server thread, then copies and checksums it on a worker while it is held still.
     * The returned future completes on the server thread with the snapshot name.
     */
    public CompletableFuture<String> captureBackup(String reason) throws IOException {
        requireMainThread();
        ensureCanCreateBranch();
        busy = true;
        CompletableFuture<String> started;
        try { started = publisher.backupOnly(reason); }
        catch (RuntimeException exception) { busy = false; throw exception; }
        return started.whenCompleteAsync((id, error) -> busy = false, serverThread);
    }

    private String actor(CommandSender sender) {
        requireAuthenticated(sender);
        return sender instanceof Player player ? competition.participantKey(player) : "console";
    }

    private void notifyAuthor(BlueprintRepository.Summary submission, Component message) {
        Branch branch = branches.get(submission.entryId());
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!competition.isAuthenticated(online) || !submission.author().equals(competition.participantKey(online))) continue;
            online.sendMessage(message);
            if (branch == null) continue;
            branch.seenDecision = submission.id().toString();
            persist(branch);
        }
    }

    private String cleanText(String text, int maximumLength) {
        if (text == null || text.isBlank() || text.length() > maximumLength || text.codePoints().anyMatch(Character::isISOControl)
                || text.indexOf('§') >= 0 || !textAllowed.test(text)) throw new IllegalArgumentException("Use clean plain text of 1–" + maximumLength + " characters.");
        return text.trim();
    }

    // ---------------------------------------------------------------- persistence

    private void loadBranches() throws IOException {
        Path directory = folder.resolve("branches");
        Files.createDirectories(directory);
        long latest = latestRevision();
        try (var paths = Files.list(directory)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".properties")).toList()) {
                Properties values = BlueprintFiles.readProperties(file);
                UUID entryId = UUID.fromString(values.getProperty("entry"));
                if (!file.equals(branchFile(entryId))) throw new IOException("Branch filename identity mismatch.");
                Branch branch = new Branch(entryId, values.getProperty("owner"), values.getProperty("world"),
                        UUID.fromString(values.getProperty("worldId")), values.getProperty("bounds"), values.getProperty("baseline"));
                branch.syncedThrough = Long.parseLong(values.getProperty("syncedThrough", "0"));
                branch.notifiedThrough = Long.parseLong(values.getProperty("notifiedThrough", Long.toString(branch.syncedThrough)));
                branch.seenDecision = values.getProperty("seenDecision", "");
                if (branch.notifiedThrough < 0 || branch.notifiedThrough > branch.syncedThrough) throw new IOException("Invalid update notice revision.");
                if (branch.syncedThrough < 0 || branch.syncedThrough > latest) throw new IOException("Invalid sync revision.");
                if (!branch.world.matches("hill_(people|place)_[a-f0-9]{12}")) throw new IOException("Invalid branch world reference.");
                Entry entry = store.entry(entryId).orElseThrow(() -> new IOException("Branch campus entry is missing."));
                String chunks = values.getProperty("chunks", "");
                if (!chunks.isEmpty()) {
                    for (String chunk : chunks.split(";")) {
                        if (!chunk.matches("-?\\d{1,7},-?\\d{1,7}")) throw new IOException("Invalid changed-area journal.");
                        branch.chunks.add(chunk);
                    }
                }
                int conflicts = Integer.parseInt(values.getProperty("conflicts", "0"));
                if (conflicts > 0) {
                    String name = values.getProperty("conflictsFile", "");
                    if (!name.matches(java.util.regex.Pattern.quote(entryId.toString()) + "\\.conflicts-[0-9a-f-]{36}\\.bin")) throw new IOException("Invalid conflict journal reference.");
                    Path conflictFile = directory.resolve(name);
                    String digest = values.getProperty("conflictsSha256");
                    if (!BlueprintFiles.digest(conflictFile).equals(digest)) throw new IOException("Conflict journal checksum mismatch.");
                    for (BlockChange change : BlueprintRepository.decode(Files.readAllBytes(conflictFile), CONFLICT_LIMIT)) branch.conflicts.put(change.position(), change);
                    if (branch.conflicts.size() != conflicts) throw new IOException("Conflict journal count mismatch.");
                    branch.conflictFile = name;
                    branch.conflictDigest = digest;
                }
                branch.durableThrough = branch.syncedThrough;
                branch.conflictSnapshot = List.copyOf(branch.conflicts.values());
                branch.conflictsVersion = 1;
                branch.writtenConflictsVersion = 1;
                branch.snapshotDirty = false;
                index(branch);
                if (!validBranch(entry, branch)) throw new IOException("Campus branch ownership or bounds no longer match: " + entryId);
            }
        }
    }

    private void index(Branch branch) {
        branches.put(branch.entryId, branch);
        branchByWorld.put(branch.world, branch.entryId);
    }

    private boolean validBranch(Entry entry, Branch branch) {
        World loaded = Bukkit.getWorld(branch.world);
        return store.entry(entry.id()).orElse(null) == entry && entry.id().equals(branch.entryId)
                && entry.worldName().equals(branch.world) && entry.members().equals(Set.of(branch.owner))
                && bounds(entry).equals(branch.bounds) && (loaded == null || loaded.getUID().equals(branch.worldId));
    }

    private static boolean editable(Entry entry, BlockPosition position) { return editable(entry.editableRegions(), position); }

    private static boolean editable(List<BuildRegion> regions, BlockPosition position) {
        for (BuildRegion region : regions) if (region.contains(position.blockX(), position.blockY(), position.blockZ())) return true;
        return false;
    }

    private static boolean overlaps(List<BuildRegion> regions, String chunk) {
        String[] parts = chunk.split(",");
        int minX = Integer.parseInt(parts[0]) << 4;
        int minZ = Integer.parseInt(parts[1]) << 4;
        return regions.stream().anyMatch(region -> region.minX() <= minX + 15 && region.maxX() >= minX
                && region.minZ() <= minZ + 15 && region.maxZ() >= minZ);
    }


    private static String soleOwner(Entry entry) {
        if (entry == null || entry.members().size() != 1) throw new SecurityException("A blueprint campus must have exactly one owner; guests are stored separately.");
        return entry.members().iterator().next();
    }

    private int maximumChanges() { return Math.clamp(plugin.getConfig().getInt("blueprint.maximum-changed-blocks", 4096), 1, 8192); }
    private int maximumSnapshotChunks() { return Math.clamp(plugin.getConfig().getInt("blueprint.maximum-snapshot-chunks", 512), 16, 4096); }
    private String reviewPermission() { return plugin.getConfig().getString("blueprint.review-permission", "hill175.blueprint.review"); }
    /** The newest update number. It is read from disk once and then kept up to date as updates are published. */
    long latestRevision() throws IOException {
        long known = latestRevision;
        if (known >= 0) return known;
        known = Long.parseLong(BlueprintFiles.readProperties(folder.resolve("current.properties")).getProperty("revision"));
        latestRevision = known;
        return known;
    }
    private Path branchFile(UUID entryId) { return folder.resolve("branches").resolve(entryId + ".properties"); }
    private static String bounds(Entry entry) { return entry.region() + "|" + entry.editableRegions(); }
    private static void requireMainThread() { if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Blueprint actions require the server thread."); }
    private void requireReady() { if (!initialized || failed || closing) throw new IllegalStateException("The blueprint is unavailable until staff finish recovery and restart."); }

    private void refreshWorldPlayers(String worldName) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) return;
        for (Player player : List.copyOf(world.getPlayers())) {
            if (!competition.isAuthenticated(player)) continue;
            player.closeInventory();
            competition.refreshMovementMode(player, player.getLocation());
        }
    }

    private void failClosed(String message, Exception exception) {
        failed = true;
        reviews.clearAll();
        plugin.getLogger().log(Level.SEVERE, message, exception);
        branches.values().stream().map(branch -> branch.world).distinct().forEach(this::refreshWorldPlayers);
    }

    @Override
    public void close() {
        requireMainThread();
        if (!draft.isEmpty() && !committingDraft && initialized && !failed) commitDraftNow();
        closing = true;
        work.close();
        reviews.close();
        outlines.close();
        for (String name : List.copyOf(previews)) {
            World world = Bukkit.getWorld(name);
            if (world == null || !Bukkit.unloadWorld(world, false)) continue;
            try { BlueprintWorldFiles.deletePreview(world.getWorldFolder().toPath()); }
            catch (IOException exception) { plugin.getLogger().log(Level.WARNING, "Could not delete a blueprint preview copy.", exception); }
        }
        settleAllNow();
        branchWriter.close();
        submissions.close();
        workers.shutdown();
        try { workers.awaitTermination(10, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    /** Shutdown: saves every campus that still has unsaved blueprint work, so its journal can record all of it. */
    private void settleAllNow() {
        for (UUID id : List.copyOf(unsettled)) {
            Branch branch = branches.get(id);
            if (branch == null) continue;
            World world = Bukkit.getWorld(branch.world);
            if (world != null && world.getUID().equals(branch.worldId)) world.save(true);
            markSettled(branch);
            persist(branch);
        }
    }

    /** What the staff pipeline needs from this service. */
    private final class PublisherHost implements BlueprintPublisher.Host {
        @Override public JavaPlugin plugin() { return plugin; }
        @Override public World blueprint() { return blueprint; }
        @Override public Path folder() { return folder; }
        @Override public BlueprintRepository submissions() { return submissions; }
        @Override public BlueprintBackups backups() { return backups; }
        @Override public TickWork work() { return work; }
        @Override public ChunkTickets tickets() { return tickets; }
        @Override public Executor workers() { return workers; }
        @Override public Executor mainThread() { return serverThread; }
        @Override public long latestRevision() throws IOException { return BlueprintService.this.latestRevision(); }
        @Override public CompletableFuture<List<BlockChange>> packet(long number) { return BlueprintService.this.packet(number); }
        @Override public void requirePending(BlueprintRepository.Submission submission) { BlueprintService.this.requirePending(submission); }
        @Override public void clearReviews() { reviews.clearAll(); }
        @Override public void blueprintChanging() { blueprintEpoch++; }
        @Override public void failClosed(String message, Exception exception) { BlueprintService.this.failClosed(message, exception); }

        /** Copying the journal folders while no journal or request write is in flight keeps the snapshot consistent. */
        @Override public BlueprintBackupStore.Guard backupGuard() {
            return copy -> submissions.exclusive(() -> {
                try { branchWriter.exclusive(() -> { copy.run(); return null; }); }
                catch (IOException exception) { throw exception; }
                catch (Exception exception) { throw new IOException("The recovery snapshot could not be copied.", exception); }
            });
        }

        @Override public void published(long number, UUID submissionId, UUID entryId) {
            approvals.put(number, new Approval(submissionId, entryId));
            latestRevision = number;
            blueprintEpoch++;
            enqueueBehind();
        }
    }
}
