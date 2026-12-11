package org.thehill.hill175.minigames.plugins;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.boat.OakBoat;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleEntityCollisionEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.thehill.hill175.minigames.arena.GrandPrixTrack;
import org.thehill.hill175.minigames.arena.GrandPrixTrack.Cell;
import org.thehill.hill175.minigames.arena.GrandPrixTrack.DrsZone;
import org.thehill.hill175.minigames.arena.GrandPrixTrack.Jump;
import org.thehill.hill175.minigames.arena.GrandPrixTrack.PadCell;
import org.thehill.hill175.minigames.arena.GrandPrixTrack.Progress;
import org.thehill.hill175.minigames.leaderboard.GrandPrixRecords;
import org.thehill.hill175.ui.InstructionText;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

/**
 * Owns one Hill Grand Prix grid. All queue, boat, and race operations happen on the server thread, and every boat
 * velocity change is made from the clock task (a ridden boat only takes server velocity sent from there).
 */
public final class BoatRaceLauncher implements GameLauncher, Listener {
    private static final String BOAT_TAG = "hill175_f1_race_boat";
    private static final String NAME = "Hill Grand Prix";
    private static final int MIN_DRIVERS = 1;
    private static final int TICKS_PER_SECOND = 20;
    private static final int COUNTDOWN = 12 * TICKS_PER_SECOND;
    private static final int ENTRY_CUTOFF = 3 * TICKS_PER_SECOND;
    private static final int RACE_TIMEOUT = 12 * 60 * TICKS_PER_SECOND;
    private static final int FINISH_GRACE = 60 * TICKS_PER_SECOND;
    private static final int LIGHT_STEPS = 5;
    private static final double SMOOTHING = 0.5;
    private static final double MIN_TRAVEL = 0.05;
    private static final double MAX_COMPONENT = 3.85;
    private static final double GROUND_TOLERANCE = 0.3;
    private static final int PAD_COOLDOWN = 40;
    private static final int BOOST_DISPLAY = 12;
    private static final double PAD_SPARKS_PER_LANE = 6;
    private static final int DRS_GAP = TICKS_PER_SECOND;
    private static final int DRS_WINDOW = 30 * TICKS_PER_SECOND;
    private static final int DRS_PERIOD = 6;
    // Guided jumps (the Hunt Hill bubble pool and the Bubble Steps): the clock re-sends the planned arc every tick,
    // so a jump lands where scripts/campus_games planned it whatever the boat's speed, paddling or edition. Keep these
    // in step with gp_build.py, which flies every pad cell this way before it exports the course.
    private static final double JUMP_REACH = 1.6;
    private static final int JUMP_COOLDOWN = 10;
    private static final int JUMP_LEAD = 1;
    private static final int JUMP_SETTLE = 4;
    private static final double JUMP_GRAVITY = 0.05;
    private static final double JUMP_CENTERING = 0.5;
    private static final double CLIENT_GRAVITY = 0.04;
    private static final double AIR_DRAG = 0.9;
    // Momentum given back on landings and pads follows the track more than the boat's own slide, so it never
    // throws a driver into the barrier.
    private static final double COURSE_PULL = 0.75;
    private static final int MIN_AIR_TICKS = 4;
    private static final double LAUNCH_LANDING_SPEED = 1.7;
    private static final double LANDING_CAP = 2.6;
    private static final int OFF_COURSE_TICKS = 12;
    private static final int OFF_COURSE_AIR_TICKS = 40;
    private static final double OFF_COURSE_DROP = 3;
    private static final int RESPAWN_DELAY = 10;
    private static final int NOTICE_TICKS = 20;

    private final JavaPlugin plugin;
    private final World world;
    private final GrandPrixRecords records;
    private final Map<UUID, Driver> drivers = new LinkedHashMap<>();
    private final BukkitTask preparation;
    private Location hub;
    private GrandPrixTrack track;
    private BukkitTask clock;
    private boolean closed;
    private boolean teleporting;
    private long round;
    private long tick;
    private long startAt;
    private long started;
    private long endsAt;
    private int finishes;
    private int lampsLit;
    private double fastestLap;

    public BoatRaceLauncher(JavaPlugin plugin, World raceWorld, Location hub, GrandPrixRecords records) {
        if (!MinigameWorlds.BOAT_WORLD.equals(raceWorld.getName()) || raceWorld.equals(hub.getWorld())) {
            throw new IllegalArgumentException(NAME + " needs its own circuit world");
        }
        if (!plugin.isEnabled()) throw new IllegalStateException(NAME + " requires an enabled plugin");
        this.plugin = plugin;
        this.world = raceWorld;
        this.records = Objects.requireNonNull(records, "records");
        this.hub = hub.clone();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        preparation = plugin.getServer().getScheduler().runTask(plugin, this::prepare);
    }

    private void prepare() {
        if (closed || !plugin.isEnabled()) return;
        try {
            world.getEntitiesByClass(Boat.class).stream().filter(BoatRaceLauncher::isRaceBoat).forEach(Entity::remove);
            track = GrandPrixTrack.install(world);
            clock = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.SEVERE, "Could not prepare " + NAME + ".", failure);
            close();
        }
    }

    /** A narrow exception to Hill's player-placed vehicle restriction, also used to scope race boat events. */
    public static boolean isRaceBoat(Entity entity) {
        return entity instanceof Boat && MinigameWorlds.BOAT_WORLD.equals(entity.getWorld().getName())
                && entity.getScoreboardTags().contains(BOAT_TAG);
    }

    @Override public boolean available() { return !closed && track != null && plugin.isEnabled(); }
    @Override public int minPlayers() { return MIN_DRIVERS; }
    @Override public int playing() { return drivers.size(); }
    @Override public boolean playing(Player player) { return drivers.containsKey(player.getUniqueId()); }
    @Override public void returnTo(Location hub) { this.hub = hub.clone(); }

    @Override
    public boolean hasIdleArena() {
        return available() && started == 0 && startAt == 0;
    }

    @Override
    public Optional<Opening> idleArena(int waiting) {
        return hasIdleArena() && waiting >= MIN_DRIVERS - playing() ? Optional.of(opening()) : Optional.empty();
    }

    @Override
    public Optional<Opening> startingArena() {
        return startAt != 0 && seats() > 0 ? Optional.of(opening()) : Optional.empty();
    }

    private Opening opening() {
        long currentRound = round;
        return new Opening(() -> round == currentRound ? seats() : 0,
                player -> round == currentRound ? join(player) : JoinResult.failure("That grid is no longer open."));
    }

    private int seats() {
        if (!available() || started != 0 || (startAt != 0 && startAt - tick <= ENTRY_CUTOFF)) return 0;
        return track.gridSize() - playing();
    }

    @Override
    public JoinResult join(Player player) {
        if (!available()) return JoinResult.failure(NAME + " is unavailable right now.");
        if (playing(player)) return JoinResult.failure("You are already on the grid.");
        if (seats() == 0) return JoinResult.failure("The grid is closed for this race.");
        if (!player.isOnline() || player.isDead() || !player.getWorld().equals(hub.getWorld())) {
            return JoinResult.failure("Join the " + NAME + " from the hub.");
        }
        int slot = freeSlot();
        Location berth = track.gridSlot(slot).at(world);
        Location staging = track.staging(slot).at(world);
        Driver driver = new Driver(player, slot);
        try {
            driver.boat = spawnBoat(berth);
            if (!driver.boat.isValid() || !player.teleport(staging, PlayerTeleportEvent.TeleportCause.PLUGIN)
                    || !world.equals(player.getWorld())) {
                release(driver, true, null);
                return JoinResult.failure("Could not put you on the grid. Please try again.");
            }
        } catch (RuntimeException | LinkageError failure) {
            release(driver, true, null);
            plugin.getLogger().log(Level.WARNING, "Could not put a player on the Grand Prix grid.", failure);
            return JoinResult.failure("Could not put you on the grid. Please try again.");
        }
        driver.resetMotion(berth, -1);
        drivers.put(player.getUniqueId(), driver);
        if (playing() >= MIN_DRIVERS && startAt == 0) startAt = tick + COUNTDOWN;
        tell(player, NAME + ": " + track.laps() + " laps. You board when the lights go out. Pass every gate in order and"
                + " stay on the ice; if you leave the track you are put back at the last gate. /leave retires.", NamedTextColor.AQUA);
        tell(player, "Blue lanes on the road boost you, DRS opens when you tail a rival, and the Hunt Hill bubble pool and the"
                + " striped Bubble Steps pads jump you up to the Skyway: drive straight over every pad.", NamedTextColor.AQUA);
        return JoinResult.success();
    }

    private int freeSlot() {
        for (int slot = 0; slot < track.gridSize(); slot++) {
            int candidate = slot;
            if (drivers.values().stream().noneMatch(driver -> driver.slot == candidate)) return slot;
        }
        throw new IllegalStateException("The grid is full");
    }

    private Boat spawnBoat(Location at) {
        world.getChunkAt(at);
        return world.spawn(at, OakBoat.class, boat -> {
            boat.addScoreboardTag(BOAT_TAG);
            boat.setPersistent(false);
            boat.setInvulnerable(true);
        });
    }

    @Override
    public void leave(Player player) {
        Driver driver = drivers.get(player.getUniqueId());
        if (driver != null) release(driver, true, "You retired from the " + NAME + ".");
    }

    private void tick() {
        ++tick;
        if (drivers.isEmpty()) return;
        try {
            track.updatePads(tick);
            if (tick % 5 == 0) sparkPads();
            if (started == 0) stageGrid();
            else runRace();
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "The " + NAME + " could not continue.", failure);
            endRound("The " + NAME + " stopped unexpectedly.");
        }
    }

    private void sparkPads() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (List<Cell> lane : track.activeLanes(tick)) sparkLane(lane, random);
    }

    private void sparkLane(List<Cell> lane, ThreadLocalRandom random) {
        double chance = Math.min(1, PAD_SPARKS_PER_LANE / lane.size());
        for (Cell cell : lane) {
            if (random.nextDouble() >= chance) continue;
            Particle spark = random.nextBoolean() ? Particle.ELECTRIC_SPARK : Particle.WAX_ON;
            world.spawnParticle(spark, cell.x() + 0.5, cell.y() + 1.2, cell.z() + 0.5, 1, 0.3, 0.15, 0.3, 0);
        }
    }

    // ---- grid and start ----

    private void stageGrid() {
        for (Driver driver : List.copyOf(drivers.values())) {
            if (!onCourse(driver) || !driver.boat.isValid()) release(driver, true, "Your grid seat was lost.");
        }
        if (drivers.isEmpty()) return;
        if (startAt == 0) startAt = tick + COUNTDOWN;
        long remaining = startAt - tick;
        if (remaining <= 0) {
            startRace();
            return;
        }
        lightUp(remaining);
        if (remaining % TICKS_PER_SECOND == 0) statusAll(NAME + " · lights out in " + remaining / TICKS_PER_SECOND, NamedTextColor.YELLOW);
    }

    /** Lamp step k lights at T-(5-k) seconds. */
    private void lightUp(long remaining) {
        int lit = (int) Math.clamp(LIGHT_STEPS + 1 - Math.ceil(remaining / (double) TICKS_PER_SECOND), 0, LIGHT_STEPS);
        for (; lampsLit < lit; lampsLit++) {
            track.setLamps(lampsLit, true);
            playAll(Sound.BLOCK_NOTE_BLOCK_PLING, 0.8f + 0.05f * lampsLit);
        }
    }

    private void startRace() {
        started = tick;
        endsAt = started + RACE_TIMEOUT;
        startAt = 0;
        lampsLit = 0;
        track.lampsOff();
        playAll(Sound.BLOCK_NOTE_BLOCK_PLING, 2.0f);
        for (Driver driver : List.copyOf(drivers.values())) {
            driver.boat.setVelocity(new Vector());
            if (driver.boat.addPassenger(driver.player)) driver.resetMotion(driver.boat.getLocation(), -1);
            else release(driver, true, "Your boat could not be boarded.");
        }
        statusAll("GO! · Lap 1/" + track.laps() + " · Next: " + track.gate(0).name(), NamedTextColor.GREEN);
    }

    // ---- race loop ----

    private void runRace() {
        if (tick >= endsAt) {
            endRound(finishes == 0 ? "Time is up. No driver finished the " + NAME + "." : "The " + NAME + " has ended.");
            return;
        }
        List<Driver> order = standings();
        List<Finish> arrivals = new ArrayList<>();
        for (Driver driver : order) {
            if (drivers.get(driver.player.getUniqueId()) == driver) drive(driver, order, arrivals);
        }
        arrivals.sort(Comparator.comparingDouble(Finish::ticks));
        for (Finish arrival : arrivals) finish(arrival);
    }

    private List<Driver> standings() {
        List<Driver> order = new ArrayList<>(drivers.values());
        order.sort(Comparator.comparingInt((Driver driver) -> driver.completedLaps)
                .thenComparingInt(driver -> driver.nextGate)
                .thenComparingDouble(driver -> driver.lapDistance)
                .reversed());
        return order;
    }

    private void drive(Driver driver, List<Driver> order, List<Finish> arrivals) {
        if (!onCourse(driver)) {
            release(driver, true, "You left the " + NAME + ".");
            return;
        }
        if (!seated(driver)) {
            if (tick >= driver.respawnReadyAt) respawn(driver);
            return;
        }
        Location now = driver.boat.getLocation();
        measure(driver, now);
        double crossing = track.crossing(driver.nextGate, driver.previous.getX(), driver.previous.getZ(), now.getX(), now.getZ());
        if (crossing >= 0 && passGate(driver, crossing, arrivals)) return;
        detectDrs(driver, order);
        if (offCourse(driver, now)) {
            respawn(driver);
            return;
        }
        steer(driver, now);
        driver.previous = now;
        if (tick % 2 == 0) actionBar(driver, order);
    }

    private boolean seated(Driver driver) {
        return !driver.dismounted && driver.boat.isValid() && driver.boat.equals(driver.player.getVehicle());
    }

    private boolean onCourse(Driver driver) {
        return driver.player.isOnline() && !driver.player.isDead() && world.equals(driver.player.getWorld());
    }

    /** Smoothed horizontal speed from position deltas, plus centerline progress. */
    private void measure(Driver driver, Location now) {
        Location before = driver.previous;
        driver.smoothX += (now.getX() - before.getX() - driver.smoothX) * SMOOTHING;
        driver.smoothZ += (now.getZ() - before.getZ() - driver.smoothZ) * SMOOTHING;
        driver.speed = Math.hypot(driver.smoothX, driver.smoothZ);
        driver.previousVertex = driver.vertex;
        Progress progress = track.progress(now.getX(), now.getZ(), driver.vertex);
        driver.vertex = progress.vertex();
        driver.lapDistance = track.lapDistance(progress.arc(), driver.nextGate);
    }

    /** Travel direction from the measured deltas, or the boat's facing when nearly stopped. */
    private static Vector heading(Driver driver, Location now) {
        if (driver.speed >= MIN_TRAVEL) return new Vector(driver.smoothX / driver.speed, 0, driver.smoothZ / driver.speed);
        double yaw = Math.toRadians(now.getYaw());
        return new Vector(-Math.sin(yaw), 0, Math.cos(yaw));
    }

    // ---- gates, laps and finishing ----

    /** @return true when this crossing completed the final lap */
    private boolean passGate(Driver driver, double fraction, List<Finish> arrivals) {
        double at = tick - 1 + fraction - started;
        if (driver.nextGate < track.gateCount() - 1) {
            driver.nextGate++;
            return false;
        }
        driver.nextGate = 0;
        driver.completedLaps++;
        double lap = at - driver.lapStart;
        driver.lapStart = at;
        announceLap(driver, lap);
        records.recordLap(driver.player.getUniqueId(), driver.player.getName(), lap);
        if (driver.completedLaps < track.laps()) return false;
        arrivals.add(new Finish(driver, at));
        return true;
    }

    private void announceLap(Driver driver, double lap) {
        boolean personalBest = driver.bestLap == 0 || lap < driver.bestLap;
        if (personalBest) driver.bestLap = lap;
        tell(driver.player, "Lap " + driver.completedLaps + " · " + clock(lap) + (personalBest ? " · your best lap" : ""),
                NamedTextColor.AQUA);
        if (fastestLap != 0 && lap >= fastestLap) return;
        fastestLap = lap;
        if (drivers.size() < 2) return;
        for (Driver other : drivers.values()) {
            tell(other.player, "Fastest lap: " + driver.player.getName() + " " + clock(lap), NamedTextColor.LIGHT_PURPLE);
        }
    }

    private void finish(Finish arrival) {
        Driver driver = arrival.driver();
        if (drivers.get(driver.player.getUniqueId()) != driver) return;
        String time = clock(arrival.ticks());
        records.recordFinish(driver.player.getUniqueId(), driver.player.getName(), arrival.ticks(), driver.bestLap);
        int place = ++finishes;
        if (place == 1) endsAt = Math.min(endsAt, tick + FINISH_GRACE);
        String result = driver.player.getName() + (place == 1 ? " wins the " + NAME + " in " : " finishes P" + place + " in ") + time + "!";
        for (Driver other : drivers.values()) {
            if (other != driver) tell(other.player, result, place == 1 ? NamedTextColor.GOLD : NamedTextColor.YELLOW);
        }
        release(driver, true, NAME + " · Finished P" + place + " in " + time + " · best lap " + clock(driver.bestLap) + ".");
    }

    // ---- boat control ----

    private void steer(Driver driver, Location now) {
        boolean grounded = grounded(now);
        Vector landing = trackAir(driver, now, grounded);
        Vector push = jump(driver, now, grounded);
        if (push == null) push = landing;
        if (push == null) push = boostPad(driver, now, grounded);
        if (push == null) push = drs(driver, now, grounded);
        if (push != null) apply(driver, push);
    }

    private boolean grounded(Location now) {
        int surface = track.surface(now.getBlockX(), now.getBlockZ(), now.getY());
        return surface != GrandPrixTrack.NONE && Math.abs(now.getY() - (surface + 1)) <= GROUND_TOLERANCE;
    }

    /** Tracks ground speed and air time; returns the momentum restore on the first grounded tick after a flight. */
    private Vector trackAir(Driver driver, Location now, boolean grounded) {
        if (!grounded) {
            if (driver.airTicks++ == 0) {
                driver.airStartY = driver.previous.getY();
                driver.airSpeed = driver.groundSpeed;
            }
            return null;
        }
        int airTicks = driver.airTicks;
        boolean launched = driver.launched;
        driver.airTicks = 0;
        if (driver.flight == null) driver.launched = false;
        driver.groundSpeed += (driver.speed - driver.groundSpeed) * SMOOTHING;
        if (airTicks < MIN_AIR_TICKS) return null;
        double dropped = Math.max(0, driver.airStartY - now.getY());
        double kept = launched ? LAUNCH_LANDING_SPEED : driver.airSpeed * 0.97 + 0.03 * dropped;
        double target = Math.min(LANDING_CAP, Math.max(driver.speed, kept));
        return target > driver.speed ? courseHeading(driver, now).multiply(target) : null;
    }

    /** The travel direction pulled toward the track's own direction, unless the boat is going the wrong way. */
    private Vector courseHeading(Driver driver, Location now) {
        Vector travel = heading(driver, now);
        double[] course = track.direction(driver.vertex);
        if (travel.getX() * course[0] + travel.getZ() * course[1] <= 0) return travel;
        return new Vector(course[0] * COURSE_PULL + travel.getX() * (1 - COURSE_PULL), 0,
                course[1] * COURSE_PULL + travel.getZ() * (1 - COURSE_PULL)).normalize();
    }

    private Vector boostPad(Driver driver, Location now, boolean grounded) {
        PadCell pad = track.pad(now.getBlockX(), now.getBlockZ());
        if (pad == null || !grounded || !track.padActive(pad, tick)) return null;
        Long usedAt = driver.padUsedAt.get(pad.zone());
        if (usedAt != null && tick - usedAt < PAD_COOLDOWN) return null;
        driver.padUsedAt.put(pad.zone(), tick);
        driver.boostUntil = tick + BOOST_DISPLAY;
        driver.player.playSound(now, Sound.ENTITY_FIREWORK_ROCKET_BLAST, 1f, 1f);
        world.spawnParticle(Particle.FIREWORK, now.getX(), now.getY() + 0.5, now.getZ(), 12, 0.4, 0.2, 0.4, 0.05);
        double target = Math.clamp(Math.max(driver.speed + 0.55, 2.3), 0, 3.0);
        return target > driver.speed ? courseHeading(driver, now).multiply(target) : null;
    }

    private void detectDrs(Driver driver, List<Driver> order) {
        if (driver.previousVertex < 0) return;
        for (DrsZone zone : track.drsZones()) {
            if (!track.passed(zone.detect(), driver.previousVertex, driver.vertex)) continue;
            driver.detectedAt.put(zone.id(), tick);
            if (!rivalAhead(driver, zone, order)) continue;
            driver.drs = zone;
            driver.drsInside = false;
            driver.drsExpires = tick + DRS_WINDOW;
        }
    }

    private boolean rivalAhead(Driver driver, DrsZone zone, List<Driver> order) {
        for (Driver rival : order.subList(0, Math.max(0, order.indexOf(driver)))) {
            Long crossed = rival.detectedAt.get(zone.id());
            if (crossed != null && tick - crossed <= DRS_GAP) return true;
        }
        return false;
    }

    private Vector drs(Driver driver, Location now, boolean grounded) {
        if (driver.drs == null) return null;
        if (!driver.drs.contains(driver.vertex)) {
            if (driver.drsInside || tick > driver.drsExpires) driver.drs = null;
            return null;
        }
        driver.drsInside = true;
        if (!grounded || tick % DRS_PERIOD != 0) return null;
        double target = Math.min(driver.speed * 1.06 + 0.04, 2.8);
        return target > driver.speed ? heading(driver, now).multiply(target) : null;
    }

    /**
     * Starts a guided jump when the boat reaches a jump pad, then returns the velocity for this tick of its flight. The
     * flight aims at the jump's landing vertex, at half the boat's lateral offset, and follows a parabola: every tick
     * the plugin sends the velocity that, after the client's own drag and gravity, moves the boat one planned step.
     */
    private Vector jump(Driver driver, Location now, boolean grounded) {
        Flight flight = driver.flight;
        if (flight == null) {
            Jump jump = track.jump(now.getBlockX(), now.getBlockZ());
            if (jump == null || tick < driver.jumpReadyAt || now.getY() > jump.y() + JUMP_REACH) return null;
            flight = driver.flight = plan(driver, now, jump);
            driver.launched = true;
            driver.player.playSound(now, Sound.ENTITY_FIREWORK_ROCKET_LAUNCH, 1f, 1.2f);
            world.spawnParticle(Particle.SPLASH, now.getX(), now.getY() + 0.3, now.getZ(), 30, 0.6, 0.2, 0.6, 0.1);
            world.spawnParticle(Particle.BUBBLE_POP, now.getX(), now.getY() + 0.3, now.getZ(), 16, 0.5, 0.3, 0.5, 0.05);
        }
        flight.step++;
        if (flight.step > flight.ticks || (grounded && flight.step > JUMP_SETTLE)) {
            driver.flight = null;
            driver.jumpReadyAt = tick + JUMP_COOLDOWN;
            return null;
        }
        double rise = flight.rise - JUMP_GRAVITY * (flight.step - 1) + CLIENT_GRAVITY;
        return new Vector(flight.stepX / AIR_DRAG, rise, flight.stepZ / AIR_DRAG);
    }

    private Flight plan(Driver driver, Location now, Jump jump) {
        double startX = now.getX() + driver.smoothX * JUMP_LEAD;
        double startZ = now.getZ() + driver.smoothZ * JUMP_LEAD;
        double lateral = Math.clamp(track.lateral(driver.vertex, now.getX(), now.getZ()) * JUMP_CENTERING, -jump.spread(), jump.spread());
        double[] target = track.point(jump.vertex(), lateral);
        int ticks = jump.ticks();
        double rise = (jump.targetY() + 1 - now.getY()) / ticks + JUMP_GRAVITY * (ticks - 1) / 2;
        return new Flight((target[0] - startX) / ticks, (target[1] - startZ) / ticks, rise, ticks);
    }

    private static void apply(Driver driver, Vector velocity) {
        velocity.setX(clampComponent(velocity.getX()));
        velocity.setY(clampComponent(velocity.getY()));
        velocity.setZ(clampComponent(velocity.getZ()));
        driver.boat.setVelocity(velocity);
        driver.smoothX = velocity.getX();
        driver.smoothZ = velocity.getZ();
        driver.speed = Math.hypot(driver.smoothX, driver.smoothZ);
    }

    private static double clampComponent(double value) {
        return Double.isFinite(value) ? Math.clamp(value, -MAX_COMPONENT, MAX_COMPONENT) : 0;
    }

    // ---- off course and respawn ----

    private boolean offCourse(Driver driver, Location now) {
        int x = now.getBlockX();
        int z = now.getBlockZ();
        boolean inPlay = track.inPlay(x, z);
        int reference = track.reference(x, z, now.getY());
        if (inPlay && reference != GrandPrixTrack.NONE) driver.lastReference = reference;
        boolean airborne = driver.launched || driver.flight != null;
        driver.offTicks = inPlay ? 0 : driver.offTicks + 1;
        if (driver.offTicks >= (airborne ? OFF_COURSE_AIR_TICKS : OFF_COURSE_TICKS)) return true;
        int floor = reference != GrandPrixTrack.NONE ? reference : airborne ? GrandPrixTrack.NONE : driver.lastReference;
        if (floor != GrandPrixTrack.NONE && now.getY() < floor - OFF_COURSE_DROP) return true;
        return driver.flight == null && driver.boat.isInWater() && track.jump(x, z) == null;
    }

    /** Puts the driver in a fresh boat at the respawn pose of the last gate passed; never retires them. */
    private void respawn(Driver driver) {
        GrandPrixTrack.Gate gate = track.gate(Math.floorMod(driver.nextGate - 1, track.gateCount()));
        Location target = gate.respawn().at(world);
        try {
            if (driver.boat != null) driver.boat.remove();
            teleporting = true;
            boolean moved = driver.player.teleport(target, PlayerTeleportEvent.TeleportCause.PLUGIN);
            teleporting = false;
            if (!moved) throw new IllegalStateException("The driver could not be moved to " + gate.name());
            driver.boat = spawnBoat(target);
            driver.boat.setVelocity(new Vector());
            driver.dismounted = false;
            if (!driver.boat.addPassenger(driver.player)) throw new IllegalStateException("The driver could not be seated");
        } catch (RuntimeException failure) {
            teleporting = false;
            plugin.getLogger().log(Level.WARNING, "Could not put a Grand Prix driver back on track.", failure);
            release(driver, true, "You could not be put back on track.");
            return;
        }
        driver.resetMotion(target, gate.vertex());
        driver.respawnReadyAt = tick + RESPAWN_DELAY;
        driver.noticeUntil = tick + NOTICE_TICKS;
        driver.player.sendActionBar(Component.text("Back on track", NamedTextColor.YELLOW));
    }

    // ---- display ----

    private void actionBar(Driver driver, List<Driver> order) {
        if (tick < driver.noticeUntil) {
            driver.player.sendActionBar(Component.text("Back on track", NamedTextColor.YELLOW));
            return;
        }
        int total = finishes + order.size();
        int position = finishes + order.indexOf(driver) + 1;
        var line = Component.text().color(InstructionText.BODY).append(Component.text("Lap "))
                .append(InstructionText.value(Math.min(driver.completedLaps + 1, track.laps()) + "/" + track.laps()))
                .append(Component.text(" · ")).append(InstructionText.value(clock(tick - started - driver.lapStart)))
                .append(Component.text(" · P")).append(InstructionText.value(position + "/" + total))
                .append(Component.text(" · Next: ")).append(InstructionText.action(track.gate(driver.nextGate).name()));
        if (driver.bestLap > 0) line.append(Component.text(" · Best ")).append(InstructionText.value(clock(driver.bestLap)));
        if (driver.drs != null) line.append(Component.text(" · ")).append(Component.text(
                driver.drsInside ? "DRS" : "DRS ready", NamedTextColor.GREEN));
        if (tick < driver.boostUntil) line.append(Component.text(" · ")).append(Component.text("BOOST", NamedTextColor.GOLD));
        driver.player.sendActionBar(line.build());
    }

    private static String clock(double ticks) {
        double seconds = Math.max(0, ticks) / TICKS_PER_SECOND;
        int minutes = (int) (seconds / 60);
        return String.format(Locale.ROOT, "%d:%04.1f", minutes, seconds - minutes * 60);
    }

    private void statusAll(String text, NamedTextColor color) {
        Component message = InstructionText.text(text, color);
        drivers.values().forEach(driver -> driver.player.sendActionBar(message));
    }

    private void playAll(Sound sound, float pitch) {
        for (Driver driver : drivers.values()) driver.player.playSound(driver.player.getLocation(), sound, 1f, pitch);
    }

    private static void tell(Player player, String text, NamedTextColor color) {
        player.sendMessage(InstructionText.text(text, color));
    }

    // ---- leaving and ending ----

    private void release(Driver driver, boolean returnHome, String message) {
        boolean wasDriving = drivers.remove(driver.player.getUniqueId(), driver);
        if (wasDriving && drivers.isEmpty()) resetRound();
        if (driver.boat != null) driver.boat.remove();
        Player player = driver.player;
        if (player.isOnline()) {
            if (wasDriving) player.sendActionBar(Component.empty());
            if (message != null) tell(player, message, NamedTextColor.YELLOW);
        }
        if (returnHome) sendHome(player);
    }

    private void resetRound() {
        ++round;
        startAt = started = endsAt = 0;
        finishes = 0;
        lampsLit = 0;
        fastestLap = 0;
        resetTrack();
    }

    /** Lamps off and pads at rest. */
    private void resetTrack() {
        if (track == null) return;
        try {
            track.reset();
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not reset the " + NAME + " track.", failure);
        }
    }

    private void sendHome(Player player) {
        if (!world.equals(player.getWorld()) || player.isDead()) return;
        try {
            if (!player.teleport(hub, PlayerTeleportEvent.TeleportCause.PLUGIN) && player.isOnline()) {
                plugin.getLogger().warning("Could not return a Grand Prix driver to the hub.");
            }
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "Could not return a Grand Prix driver to the hub.", failure);
        }
    }

    private void endRound(String message) {
        for (Driver driver : List.copyOf(drivers.values())) release(driver, true, message);
    }

    private boolean inRaceWorld(Player player) {
        return world.equals(player.getWorld()) && playing(player);
    }

    // ---- events ----

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Driver driver = drivers.get(event.getPlayer().getUniqueId());
        if (started != 0 || driver == null || !world.equals(event.getFrom().getWorld()) || !event.hasChangedPosition()) return;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (teleporting) return;
        Driver driver = drivers.get(event.getPlayer().getUniqueId());
        if (driver == null || !world.equals(event.getPlayer().getWorld())) return;
        if (event.getTo() != null && world.equals(event.getTo().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBoard(VehicleEnterEvent event) {
        if (!isRaceBoat(event.getVehicle())) return;
        Driver driver = drivers.get(event.getEntered().getUniqueId());
        if (started == 0 || driver == null || driver.dismounted || !event.getVehicle().equals(driver.boat)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDismount(EntityDismountEvent event) {
        Driver driver = drivers.get(event.getEntity().getUniqueId());
        if (driver != null && isRaceBoat(event.getDismounted()) && event.getDismounted().equals(driver.boat)) driver.dismounted = true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (isRaceBoat(event.getEntity()) || (event.getEntity() instanceof Player player && inRaceWorld(player))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBoatDestroy(VehicleDestroyEvent event) {
        if (isRaceBoat(event.getVehicle())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBoatDamage(VehicleDamageEvent event) {
        if (isRaceBoat(event.getVehicle())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCollision(VehicleEntityCollisionEvent event) {
        if (isRaceBoat(event.getVehicle())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (inRaceWorld(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (inRaceWorld(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (!world.equals(event.getFrom()) || world.equals(event.getPlayer().getWorld())) return;
        Driver driver = drivers.get(event.getPlayer().getUniqueId());
        if (driver != null) release(driver, false, null);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Driver driver = drivers.get(event.getPlayer().getUniqueId());
        if (driver != null) release(driver, true, null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (!world.equals(player.getWorld())) return;
        Driver driver = drivers.get(player.getUniqueId());
        if (driver != null) release(driver, false, null);
        event.setRespawnLocation(hub);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (world.equals(player.getWorld()) && !playing(player)) sendHome(player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onUnload(WorldUnloadEvent event) {
        if (world.equals(event.getWorld())) close();
    }

    @EventHandler
    public void onDisable(PluginDisableEvent event) {
        if (event.getPlugin() == plugin) close();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        preparation.cancel();
        if (clock != null) clock.cancel();
        HandlerList.unregisterAll(this);
        endRound(NAME + " is closing.");
        resetTrack();
        track = null;
    }

    private static final class Driver {
        final Player player;
        final int slot;
        final Map<Integer, Long> padUsedAt = new HashMap<>();
        final Map<Integer, Long> detectedAt = new HashMap<>();
        Boat boat;
        Location previous;
        double smoothX;
        double smoothZ;
        double speed;
        int vertex;
        int previousVertex;
        double lapDistance;
        int nextGate;
        int completedLaps;
        double lapStart;
        double bestLap;
        int airTicks;
        double airStartY;
        double airSpeed;
        double groundSpeed;
        boolean launched;
        Flight flight;
        int offTicks;
        int lastReference;
        long jumpReadyAt;
        long respawnReadyAt;
        long noticeUntil;
        long boostUntil;
        DrsZone drs;
        boolean drsInside;
        long drsExpires;
        boolean dismounted;

        Driver(Player player, int slot) {
            this.player = player;
            this.slot = slot;
        }

        /** Forgets measured motion after the boat was placed at {@code at}; {@code hint} is its centerline vertex or -1. */
        void resetMotion(Location at, int hint) {
            previous = at.clone();
            smoothX = smoothZ = speed = groundSpeed = airSpeed = 0;
            vertex = hint;
            previousVertex = -1;
            airTicks = 0;
            launched = false;
            flight = null;
            offTicks = 0;
            lastReference = (int) Math.floor(at.getY()) - 1;
            drs = null;
            drsInside = false;
        }
    }

    private record Finish(Driver driver, double ticks) { }

    /** A guided jump in progress: the per-tick horizontal step, the first vertical step and the flight time. */
    private static final class Flight {
        final double stepX;
        final double stepZ;
        final double rise;
        final int ticks;
        int step;

        Flight(double stepX, double stepZ, double rise, int ticks) {
            this.stepX = stepX;
            this.stepZ = stepZ;
            this.rise = rise;
            this.ticks = ticks;
        }
    }
}
