package org.thehill.hill175.replay;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One viewer's replay: its scenes live in bands of the shared {@link ReplayWorld}. Server thread only. */
final class ReplayStage implements Listener, AutoCloseable {
    static final String PREFIX = ReplayWorld.PREFIX;
    private static final double VIEW_RADIUS_SQUARED = 28 * 28;
    private static final int ACTOR_WAIT_TICKS = 20;
    /** Server-thread time all replay stages together may spend placing blocks in one tick. */
    private static final long TICK_BUDGET_NANOS = 3_000_000L;
    private static final long LAGGING_BUDGET_NANOS = 1_000_000L;
    private static final long STAGE_BUDGET_NANOS = 2_000_000L;
    private static int budgetTick = Integer.MIN_VALUE;
    private static long budgetLeft;

    private final JavaPlugin plugin;
    private final ReplayWorld space;
    private final UUID viewerId;
    private final BuildTape tape;
    private final LinkedHashSet<BuildTape.BlockPos> pending = new LinkedHashSet<>();
    private final Map<String, BlockData> palette = new HashMap<>();
    private final BukkitTask render;
    private World world;
    private ReplayWorld.Scene scene;
    /** The next scene, mapped ahead of time by {@link #prepare} while the current one keeps playing. */
    private ReplayWorld.Scene incoming;
    private Mannequin actor;
    private ActorChunk actorChunk;
    private ActorChunk pendingActorChunk;
    private int actorWait;
    private boolean closed;
    private BuildTape.Segment segment;
    private long localTime;
    private int applied;
    private int generatedAt;
    private Location pendingPose;
    private boolean swingAfterRender;
    /** World chunks held loaded for the most recent {@link #prepare} target. */
    private Set<Long> area = Set.of();
    private ReplayWorld.Scene areaScene;
    private long areaCenter = Long.MIN_VALUE;
    private boolean areaLoading;

    ReplayStage(JavaPlugin plugin, ReplayWorld space, UUID viewerId, BuildTape tape) {
        this.plugin = plugin;
        this.space = space;
        this.viewerId = viewerId;
        this.tape = tape;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        render = Bukkit.getScheduler().runTaskTimer(plugin, this::renderBlocks, 1L, 1L);
    }

    boolean owns(World candidate) { return !closed && (scene != null || incoming != null) && space.is(candidate); }
    boolean ready() { return pending.isEmpty() && pendingPose == null; }
    /** True while {@link #prepare} is still waiting for replay terrain to load. */
    boolean loadingArea() { return areaLoading; }

    /**
     * Holds the 3x3 chunks around the recorded player at {@code time} with plugin tickets, so the chunk system
     * loads them in the background and keeps them. Returns true once show(time) cannot trigger a synchronous chunk
     * load; callers keep the replay paused and retry on later ticks.
     */
    boolean prepare(long time) throws IOException {
        if (closed) throw new IOException("This replay stage is closed.");
        var cursor = tape.at(time);
        var pose = cursor.segment().poseAt(cursor.time());
        ReplayWorld.Scene target = scene;
        if (segment != cursor.segment()) {
            if (incoming == null || incoming.segment() != cursor.segment()) {
                discardIncoming();
                incoming = space.open(cursor.segment(), cursor.time());
            }
            target = incoming;
        }
        areaLoading = !holdArea(target, pose.x(), pose.z());
        return !areaLoading;
    }

    private boolean holdArea(ReplayWorld.Scene target, double x, double z) {
        int centerX = target.worldChunkX((int) Math.floor(x) >> 4);
        int centerZ = (int) Math.floor(z) >> 4;
        long center = BuildTape.chunkKey(centerX, centerZ);
        if (target != areaScene || center != areaCenter) {
            Set<Long> wanted = new HashSet<>(16);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) wanted.add(BuildTape.chunkKey(centerX + dx, centerZ + dz));
            }
            for (long key : wanted) if (!area.contains(key)) space.retain(chunkX(key), chunkZ(key));
            for (long key : area) if (!wanted.contains(key)) space.release(chunkX(key), chunkZ(key));
            area = wanted;
            areaScene = target;
            areaCenter = center;
        }
        World loadedWorld = target.world();
        for (long key : area) if (!loadedWorld.isChunkLoaded(chunkX(key), chunkZ(key))) return false;
        return true;
    }

    private void releaseArea() {
        for (long key : area) space.release(chunkX(key), chunkZ(key));
        area = Set.of();
        areaScene = null;
        areaCenter = Long.MIN_VALUE;
        areaLoading = false;
    }

    private static int chunkX(long key) { return (int) (key >> 32); }
    private static int chunkZ(long key) { return (int) key; }

    private void discardIncoming() {
        ReplayWorld.Scene unused = incoming;
        incoming = null;
        if (unused == null) return;
        if (areaScene == unused) releaseArea();
        unused.close();
    }

    boolean allowsMovement(Location destination) {
        Location anchor = pendingPose;
        if (anchor == null && actor != null) anchor = actor.getLocation();
        return anchor != null && inView(anchor, destination);
    }

    private static boolean inView(Location anchor, Location destination) {
        return anchor.getWorld().equals(destination.getWorld()) && anchor.distanceSquared(destination) <= VIEW_RADIUS_SQUARED;
    }

    void show(Player viewer, long time) throws IOException {
        if (!viewerId.equals(viewer.getUniqueId())) throw new IllegalArgumentException("Wrong replay viewer.");
        if (closed) throw new IOException("This replay stage is closed.");
        var cursor = tape.at(time);
        var pose = cursor.segment().poseAt(cursor.time());
        if (segment != cursor.segment()) {
            switchScene(viewer, cursor, pose);
            return;
        }
        int target = segment.editCountAt(cursor.time());
        localTime = cursor.time();
        boolean swing = false;
        long previousChunk = Long.MIN_VALUE;
        boolean loaded = false;
        for (int index = Math.min(applied, target); index < Math.max(applied, target); index++) {
            var edit = segment.edits().get(index);
            long chunk = BuildTape.chunkKey(edit.x() >> 4, edit.z() >> 4);
            if (chunk != previousChunk) {
                loaded = world.isChunkLoaded(scene.worldChunkX(edit.x() >> 4), edit.z() >> 4);
                previousChunk = chunk;
            }
            if (loaded) pending.add(edit.position());
            swing |= edit.subject();
        }
        applied = target;
        Location position = location(pose);
        if (!inView(position, viewer.getLocation())
                && (!viewer.teleport(vantage(position)) || closed || !world.equals(viewer.getWorld()))) {
            throw new IOException("Could not follow the recorded player.");
        }
        holdActorDestination(position);
        pendingPose = position;
        swingAfterRender = swing;
        finishFrame();
    }

    private void holdActorDestination(Location position) {
        ActorChunk target = new ActorChunk(position);
        if (target.equals(pendingActorChunk)) return;
        if (pendingActorChunk != null) pendingActorChunk.release(space);
        pendingActorChunk = null;
        if (!target.equals(actorChunk)) {
            pendingActorChunk = target;
            target.retain(space);
        }
    }

    void finishFrame() throws IOException {
        if (!pending.isEmpty() || pendingPose == null || closed) return;
        if (actor == null || !actor.isValid()) {
            if (++actorWait >= ACTOR_WAIT_TICKS) throw new IOException("The replay figure is no longer available.");
            return;
        }
        if (!actor.getLocation().equals(pendingPose)) {
            if (!actor.teleport(pendingPose)) throw new IOException("Could not move the replay figure.");
            actor.setBodyYaw(pendingPose.getYaw());
        }
        if (pendingActorChunk != null) {
            actorChunk.release(space);
            actorChunk = pendingActorChunk;
            pendingActorChunk = null;
        }
        pendingPose = null;
        actorWait = 0;
        if (swingAfterRender) actor.swingMainHand();
        swingAfterRender = false;
    }

    private void switchScene(Player viewer, BuildTape.Cursor cursor, BuildTape.Pose pose) throws IOException {
        ReplayWorld.Scene previous = scene;
        var next = cursor.segment();
        ReplayWorld.Scene entered;
        if (incoming != null && incoming.segment() == next) {
            entered = incoming;
            incoming = null;
        } else {
            discardIncoming();
            entered = space.open(next, cursor.time());
        }
        scene = entered;
        world = entered.world();
        segment = next;
        localTime = cursor.time();
        applied = segment.editCountAt(localTime);
        generatedAt = entered.generatedAt();
        pending.clear();
        // Chunks prepared ahead of time were generated at the opening frame; re-render them if time moved since.
        if (applied != generatedAt) {
            for (Chunk chunk : world.getLoadedChunks()) {
                if (entered.containsChunk(chunk.getX())) queueChunk(entered.sourceChunkX(chunk.getX()), chunk.getZ());
            }
        }
        Location position = location(pose);
        Location view = vantage(position);
        withdrawActor();
        if (!viewer.teleport(view) || closed || !world.equals(viewer.getWorld())) throw new IOException("Could not enter the private replay.");
        spawnActor(viewer, position);
        viewer.sendMessage(Component.text(tape.name() + " • " + segment.world(), NamedTextColor.AQUA));
        if (previous != null) previous.close();
    }

    private Location location(BuildTape.Pose pose) {
        return new Location(world, pose.x() + scene.offsetBlocks(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
    }

    private Location vantage(Location position) {
        Location target = position.clone().add(0, 1.5, 0);
        for (double distance : new double[]{4, 2}) {
            for (int offset : new int[]{0, 90, -90, 180}) {
                double angle = Math.toRadians(position.getYaw() + offset);
                Location view = position.clone().add(distance * Math.sin(angle), distance / 2, -distance * Math.cos(angle));
                Location eye = view.clone().add(0, 1.62, 0);
                // Never force a synchronous chunk load on the server thread; prepare() loads the area first.
                if (!world.isChunkLoaded(view.getBlockX() >> 4, view.getBlockZ() >> 4)) continue;
                if (!view.getBlock().isPassable() || !eye.getBlock().isPassable()) continue;
                var direction = target.toVector().subtract(eye.toVector());
                if (world.rayTraceBlocks(eye, direction, direction.length(), org.bukkit.FluidCollisionMode.NEVER, true) == null) {
                    return view.setDirection(direction);
                }
            }
        }
        return position.clone();
    }

    private void spawnActor(Player viewer, Location position) throws IOException {
        if (actor != null) throw new IllegalStateException("The previous replay figure has not been removed.");
        actorChunk = new ActorChunk(position);
        actorChunk.retain(space);
        actor = world.spawn(position, Mannequin.class, mannequin -> {
            mannequin.customName(Component.text(tape.name(), NamedTextColor.GOLD));
            mannequin.setCustomNameVisible(true);
            mannequin.setDescription(null);
            mannequin.setGravity(false);
            mannequin.setImmovable(true);
            mannequin.setInvulnerable(true);
            mannequin.setCollidable(false);
            mannequin.setPersistent(false);
            mannequin.setVisibleByDefault(false);
        });
        if (!actor.isValid()) throw new IOException("Could not spawn the replay figure.");
        viewer.showEntity(plugin, actor);
    }

    void withdrawActor() {
        Mannequin previous = actor;
        ActorChunk previousChunk = actorChunk;
        ActorChunk destinationChunk = pendingActorChunk;
        actor = null;
        actorChunk = null;
        pendingActorChunk = null;
        pendingPose = null;
        actorWait = 0;
        swingAfterRender = false;
        try {
            if (previous != null) {
                try {
                    Player viewer = Bukkit.getPlayer(viewerId);
                    if (plugin.isEnabled() && viewer != null && viewer.getWorld().equals(previous.getWorld())) {
                        viewer.hideEntity(plugin, previous);
                    }
                } finally {
                    previous.remove();
                }
            }
        } finally {
            try {
                if (destinationChunk != null) destinationChunk.release(space);
            } finally {
                if (previousChunk != null) previousChunk.release(space);
            }
        }
    }

    @EventHandler public void chunkLoaded(ChunkLoadEvent event) {
        ReplayWorld.Scene current = scene;
        if (current == null || !world.equals(event.getWorld())) return;
        int chunkX = event.getChunk().getX();
        if (current.containsChunk(chunkX) && (!event.isNewChunk() || applied != generatedAt)) {
            queueChunk(current.sourceChunkX(chunkX), event.getChunk().getZ());
        }
    }

    private void queueChunk(int sourceChunkX, int chunkZ) {
        segment.positions(BuildTape.chunkKey(sourceChunkX, chunkZ)).forEach(pending::add);
    }

    /** Places pending blocks within a per-tick time budget shared by every viewer, smaller while the server lags. */
    private void renderBlocks() {
        if (pending.isEmpty() || scene == null) return;
        int tick = Bukkit.getCurrentTick();
        if (tick != budgetTick) {
            budgetTick = tick;
            budgetLeft = Bukkit.getAverageTickTime() > 40 ? LAGGING_BUDGET_NANOS : TICK_BUDGET_NANOS;
        }
        if (budgetLeft <= 0) return;
        long started = System.nanoTime();
        long deadline = started + Math.min(budgetLeft, STAGE_BUDGET_NANOS);
        int offset = scene.offsetBlocks();
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        for (int count = 1; !pending.isEmpty(); count++) {
            if ((count & 15) == 0 && System.nanoTime() >= deadline) break;
            var pos = pending.removeFirst();
            int x = pos.x() + offset;
            if (pos.y() < minY || pos.y() >= maxY || !world.isChunkLoaded(x >> 4, pos.z() >> 4)) continue;
            var state = palette.computeIfAbsent(segment.stateAt(pos, localTime), Bukkit::createBlockData);
            var block = world.getBlockAt(x, pos.y(), pos.z());
            if (!block.getBlockData().equals(state)) block.setBlockData(state, false);
        }
        budgetLeft -= System.nanoTime() - started;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        render.cancel();
        HandlerList.unregisterAll(this);
        try {
            withdrawActor();
        } finally {
            releaseArea();
            discardIncoming();
            ReplayWorld.Scene current = scene;
            scene = null;
            if (current != null) current.close();
        }
    }

    private record ActorChunk(int x, int z) {
        ActorChunk(Location position) { this(position.getBlockX() >> 4, position.getBlockZ() >> 4); }
        void retain(ReplayWorld space) { space.retain(x, z); }
        void release(ReplayWorld space) { space.release(x, z); }
    }
}
