package org.thehill.hill175.minigames.arena;

import static org.thehill.hill175.minigames.arena.ArenaLayout.FLOOR;
import static org.thehill.hill175.minigames.arena.ArenaLayout.RACE_LAST;
import static org.thehill.hill175.minigames.arena.ArenaLayout.RUN_BOTTOM;

import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.util.TriState;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.entity.Player;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.thehill.hill175.minigames.arena.ArenaLayout.Game;
import org.thehill.hill175.minigames.arena.ArenaLayout.Tile;

public final class ArenaEngine implements Listener {
    private static final int COUNTDOWN = 60;
    private static final int ROUND_LIMIT = 20 * 150;
    private static final int RESULTS_TIME = 45;
    private static final int RUN_DELAY = 10;
    private static final double FOOTPRINT_EDGE = 0.299;
    private static final int DANCE_RESET = 40;
    private static final int PLATFORM_Y = FLOOR + 11;
    private static final int SPAWN_X = 1;
    private static final int SPAWN_Z = -6;
    private static final Title.Times TITLE_TIMES = Title.Times.times(
            Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150));
    private static final Map<Material, NamedTextColor> DANCE_TEXT = Map.of(
            Material.RED_WOOL, NamedTextColor.RED, Material.YELLOW_WOOL, NamedTextColor.YELLOW,
            Material.LIME_WOOL, NamedTextColor.GREEN, Material.LIGHT_BLUE_WOOL, NamedTextColor.AQUA,
            Material.PINK_WOOL, NamedTextColor.LIGHT_PURPLE, Material.ORANGE_WOOL, NamedTextColor.GOLD);

    private record Cell(int x, int y, int z) {}
    private record ChunkPosition(int x, int z) {}
    private record Blast(double destination, int endsAt) {}

    private static final class Round {
        private final Game game;
        private final Runnable finished;
        private final Map<UUID, Player> players = new LinkedHashMap<>();
        private final Map<UUID, Location> startingPositions = new HashMap<>();
        private final Set<UUID> alive = new LinkedHashSet<>();
        private final Map<UUID, Integer> checkpoints = new HashMap<>();
        private final Map<UUID, Blast> blasts = new HashMap<>();
        private final Map<Cell, Integer> collapsing = new HashMap<>();
        private final Set<Cell> snow = new LinkedHashSet<>();
        private final Random random = new Random();
        private List<Tile> danceTiles;
        private Material danceTarget;
        private int danceRound;
        private int danceChange;
        private boolean danceDropped;
        private int tick = -COUNTDOWN;
        private int completeAt = Integer.MAX_VALUE;
        private boolean solo;

        private Round(Game game, Runnable finished) {
            this.game = game;
            this.finished = finished;
        }
    }

    private static final class ArenaGenerator extends ChunkGenerator {
        @Override
        public Location getFixedSpawnLocation(World world, Random random) {
            return arenaSpawn(world);
        }

        @Override
        public void generateSurface(WorldInfo world, Random random, int chunkX, int chunkZ, ChunkData chunk) {
            if (chunkX != (SPAWN_X >> 4) || chunkZ != (SPAWN_Z >> 4)) return;
            int x = SPAWN_X & 15;
            int z = SPAWN_Z & 15;
            chunk.setRegion(x - 1, PLATFORM_Y, z - 1, x + 2, PLATFORM_Y + 1, z + 2, Material.SMOOTH_QUARTZ);
        }
    }

    private static Location arenaSpawn(World world) {
        return new Location(world, SPAWN_X + 0.5, PLATFORM_Y + 1, SPAWN_Z + 0.5);
    }

    private final JavaPlugin plugin;
    private World world;
    private Round round;
    private BukkitTask clock;

    public ArenaEngine(JavaPlugin plugin) {
        this(plugin, null);
    }

    ArenaEngine(JavaPlugin plugin, World world) {
        this.plugin = plugin;
        this.world = world;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public boolean playing() {
        return round != null;
    }

    public void start(String gameId, List<Player> players, Runnable finished) {
        if (playing()) throw new IllegalStateException("An arena round is already running");
        Game game = Game.fromId(gameId);
        prepare();
        List<Tile> course = ArenaLayout.course(game);
        for (Tile tile : course) place(game, tile, tile.material());
        buildGallery(game);

        Round next = new Round(game, finished);
        List<Player> starting = players.stream().filter(Player::isOnline).distinct().toList();
        if (starting.isEmpty()) {
            finished.run();
            return;
        }

        next.solo = starting.size() == 1;
        if (game == Game.SPLEEF) {
            for (Tile tile : course) {
                next.snow.add(new Cell(game.originX() + tile.x(), tile.y(), tile.z()));
            }
        }
        round = next;
        try {
            for (int i = 0; i < starting.size(); i++) {
                Player player = starting.get(i);
                Location spawn = spawn(game, i, starting.size());
                next.players.put(player.getUniqueId(), player);
                next.startingPositions.put(player.getUniqueId(), spawn);
                next.alive.add(player.getUniqueId());
                next.checkpoints.put(player.getUniqueId(), 0);
                preparePlayer(player, game, spawn);
            }
            clock = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
        } catch (RuntimeException failure) {
            cleanup(false);
            throw failure;
        }
    }

    public void leave(Player player) {
        Round current = round;
        if (current == null || current.players.remove(player.getUniqueId()) == null) return;
        current.alive.remove(player.getUniqueId());
        current.startingPositions.remove(player.getUniqueId());
        current.checkpoints.remove(player.getUniqueId());
        current.blasts.remove(player.getUniqueId());
        resetPlayer(player);
    }

    public void close() {
        cleanup(false);
        if (world != null) world.removePluginChunkTickets(plugin);
        HandlerList.unregisterAll(this);
    }

    public void prepare() {
        if (world != null) return;
        ArenaGenerator generator = new ArenaGenerator();
        world = WorldCreator.name("hill175_arenas").generator(generator)
                .generateStructures(false).keepSpawnLoaded(TriState.FALSE).createWorld();
        if (world == null) throw new IllegalStateException("Could not create the minigame arena world");
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.TNT_EXPLODES, false);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRules.RESPAWN_RADIUS, 0);
        world.setGameRule(GameRules.PVP, false);
        world.setTime(6000);
        world.setStorm(false);

        Set<ChunkPosition> chunks = new HashSet<>();
        for (Game game : Game.values()) {
            for (Tile tile : ArenaLayout.course(game)) {
                chunks.add(new ChunkPosition((game.originX() + tile.x()) >> 4, tile.z() >> 4));
            }
        }
        for (ChunkPosition chunk : chunks) world.addPluginChunkTicket(chunk.x(), chunk.z(), plugin);

        buildGallery(Game.SPLEEF);
        world.setSpawnLocation(arenaSpawn(world));
    }

    private void buildGallery(Game game) {
        for (int x = -15; x <= 15; x++) {
            for (int z = -7; z <= -4; z++) {
                block(game.originX() + x, PLATFORM_Y, z).setType(Material.SMOOTH_QUARTZ, false);
            }
        }
    }

    private Location spawn(Game game, int index, int total) {
        if (game == Game.TNT_JUMP) {
            double x = -6.5 + (index + 0.5) * 14 / total;
            return new Location(world, game.originX() + x, FLOOR + 1, 0.5, 0, 0);
        }
        double angle = index * Math.TAU / total;
        double x = Math.cos(angle) * 7;
        double z = Math.sin(angle) * 7;
        return new Location(world, game.originX() + x + 0.5, FLOOR + 1, z + 0.5,
                (float) Math.toDegrees(angle) + 90, 0);
    }

    private void preparePlayer(Player player, Game game, Location spawn) {
        player.getInventory().clear();
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        player.setGameMode(game == Game.SPLEEF ? GameMode.SURVIVAL : GameMode.ADVENTURE);
        player.setFoodLevel(20);
        player.setSaturation(20);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.setCollidable(false);
        if (!player.teleport(spawn)) throw new IllegalStateException("Could not move " + player.getName() + " to the arena");
        player.setVelocity(new Vector());
        if (game == Game.SPLEEF) {
            ItemStack shovel = new ItemStack(Material.DIAMOND_SHOVEL);
            shovel.editMeta(meta -> meta.setUnbreakable(true));
            player.getInventory().setItem(0, shovel);
        } else if (game == Game.TNT_JUMP) {
            ItemStack charge = new ItemStack(Material.FIRE_CHARGE);
            charge.editMeta(meta -> meta.displayName(Component.text("Blast Charge", NamedTextColor.GOLD)));
            player.getInventory().setItem(0, charge);
        }
        player.getInventory().setHeldItemSlot(0);
        player.sendMessage(Component.text(game.instructions, NamedTextColor.AQUA));
    }

    private void tick() {
        Round current = round;
        if (current == null) return;
        current.tick++;
        if (current.tick >= current.completeAt) {
            cleanup(true);
            return;
        }
        if (current.tick % 20 == 0) confineSpectators(current);
        if (current.completeAt != Integer.MAX_VALUE) return;
        if (current.alive.isEmpty()) {
            result(current, List.of());
            return;
        }
        if (current.tick < 0) {
            if (current.tick % 20 == 0 || current.tick == -COUNTDOWN + 1) {
                int seconds = (-current.tick + 19) / 20;
                title(current, Component.text(seconds, NamedTextColor.GOLD), Component.text(current.game.title));
            }
            return;
        }
        if (current.tick == 0) {
            positionForStart(current);
            title(current, Component.text("Go!", NamedTextColor.GREEN), Component.empty());
            if (current.game == Game.BLOCK_PARTY) openDanceFloor(current);
        }

        if (current.game == Game.TNT_RUN) crumble(current);
        if (current.game == Game.BLOCK_PARTY) dance(current);

        List<Player> finishers = new ArrayList<>();
        for (UUID id : List.copyOf(current.alive)) {
            Player player = current.players.get(id);
            if (!player.isOnline()) {
                leave(player);
                continue;
            }
            Location here = player.getLocation();
            if (outside(current, here)) {
                if (current.game == Game.TNT_JUMP) recoverRunner(current, player);
                else eliminate(current, player);
                continue;
            }
            if (current.game == Game.TNT_JUMP) {
                carryBlast(current, player, here);
                if (advanceRunner(current, player, here)) finishers.add(player);
            }
            if (current.game == Game.TNT_RUN && current.tick >= 15) registerFootsteps(current, here);
        }
        if (!finishers.isEmpty()) {
            result(current, finishers);
        } else if (current.alive.isEmpty()) {
            result(current, List.of());
        } else if (!current.solo && current.alive.size() == 1) {
            result(current, remaining(current));
        } else if (current.tick >= ROUND_LIMIT) {
            result(current, List.of());
        } else if (current.tick % 20 == 0) {
            updateStatus(current);
        }
    }

    private void positionForStart(Round current) {
        for (UUID id : current.alive) {
            Player player = current.players.get(id);
            Location spawn = current.startingPositions.get(id);
            Location here = player.getLocation();
            if (!world.equals(here.getWorld()) || here.distanceSquared(spawn) > 0.0001) {
                player.teleport(spawn);
            }
            player.setVelocity(new Vector());
            player.setFallDistance(0);
        }
        current.startingPositions.clear();
    }

    private void confineSpectators(Round current) {
        for (Player player : current.players.values()) {
            if (current.alive.contains(player.getUniqueId())) continue;
            Location here = player.getLocation();
            double x = here.getX() - current.game.originX();
            if (!world.equals(here.getWorld()) || Math.abs(x) > 32 || here.getY() < RUN_BOTTOM - 8
                    || here.getY() > FLOOR + 32 || here.getZ() < -28 || here.getZ() > 80) {
                player.teleport(gallery(current));
            }
        }
    }

    private boolean outside(Round current, Location here) {
        double x = here.getX() - current.game.originX();
        double z = here.getZ();
        if (!world.equals(here.getWorld()) || here.getY() < RUN_BOTTOM - 5 || Math.abs(x) > 25) return true;
        if (current.game == Game.TNT_JUMP) {
            return here.getY() < FLOOR - 4 || z < -10 || z > ArenaLayout.RACE_SPACING * RACE_LAST + 10;
        }
        return Math.abs(z) > 25 || (current.game != Game.TNT_RUN && here.getY() < FLOOR - 4);
    }

    private boolean advanceRunner(Round current, Player player, Location here) {
        if (!player.isOnGround() || !onTop(here, FLOOR)) return false;
        int stage = ArenaLayout.raceStage(here.getX() - current.game.originX(), here.getZ());
        UUID id = player.getUniqueId();
        if (stage != current.checkpoints.get(id) + 1) return false;
        current.checkpoints.put(id, stage);
        player.playSound(net.kyori.adventure.sound.Sound.sound(
                Key.key("minecraft:block.note_block.pling"), net.kyori.adventure.sound.Sound.Source.BLOCK, 0.8f, 1.3f));
        return stage == RACE_LAST;
    }

    private void recoverRunner(Round current, Player player) {
        current.blasts.remove(player.getUniqueId());
        int stage = current.checkpoints.get(player.getUniqueId());
        player.teleport(new Location(world, current.game.originX() + ArenaLayout.raceCenterX(stage) + 0.5, FLOOR + 1,
                stage * ArenaLayout.RACE_SPACING + 0.5));
        player.setVelocity(new Vector());
        player.setFallDistance(0);
    }

    private void carryBlast(Round current, Player player, Location here) {
        UUID id = player.getUniqueId();
        Blast blast = current.blasts.get(id);
        if (blast == null) return;
        double distance = blast.destination() - here.getZ();
        Vector velocity = player.getVelocity();
        if (distance <= 0.2 || current.tick >= blast.endsAt()) {
            current.blasts.remove(id);
            player.setVelocity(velocity.setZ(0));
            return;
        }
        player.setVelocity(velocity.setZ(Math.min(distance, 0.78)));
    }

    private static boolean onTop(Location location, int y) {
        return location.getY() >= y + 0.99 && location.getY() <= y + 1.1;
    }

    private void registerFootsteps(Round current, Location where) {
        int y = where.getBlockY() - 1;
        if (y > FLOOR || y < RUN_BOTTOM || (FLOOR - y) % 6 != 0 || !onTop(where, y)) return;
        for (double x : new double[]{where.getX() - FOOTPRINT_EDGE, where.getX() + FOOTPRINT_EDGE}) {
            for (double z : new double[]{where.getZ() - FOOTPRINT_EDGE, where.getZ() + FOOTPRINT_EDGE}) {
                Cell cell = new Cell((int) Math.floor(x), y, (int) Math.floor(z));
                Block tile = block(cell.x(), cell.y(), cell.z());
                if (tile.getType() == Material.SANDSTONE || tile.getType() == Material.RED_SANDSTONE) {
                    current.collapsing.putIfAbsent(cell, current.tick + RUN_DELAY);
                }
            }
        }
    }

    private void crumble(Round current) {
        current.collapsing.entrySet().removeIf(entry -> {
            if (entry.getValue() > current.tick) return false;
            Cell cell = entry.getKey();
            block(cell.x(), cell.y(), cell.z()).setType(Material.AIR, false);
            block(cell.x(), cell.y() - 1, cell.z()).setType(Material.AIR, false);
            return true;
        });
    }

    private void openDanceFloor(Round current) {
        current.danceTiles = ArenaLayout.danceFloor(current.random);
        for (Tile tile : current.danceTiles) place(current.game, tile, tile.material());
        current.danceTarget = ArenaLayout.target(current.danceTiles, current.random);
        current.danceChange = current.tick + ArenaLayout.danceWindowTicks(current.danceRound);
        current.danceDropped = false;
        for (Player player : remaining(current)) {
            player.getInventory().setItem(0, new ItemStack(current.danceTarget));
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0.9f, 1.1f);
        }
    }

    private void dance(Round current) {
        if (current.tick >= current.danceChange) {
            if (current.danceDropped) {
                current.danceRound++;
                openDanceFloor(current);
            } else {
                for (Tile tile : current.danceTiles) {
                    if (tile.material() != current.danceTarget) place(current.game, tile, Material.AIR);
                }
                current.danceDropped = true;
                current.danceChange = current.tick + DANCE_RESET;
                for (Player player : remaining(current)) {
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASEDRUM, 1f, 0.7f);
                    player.sendActionBar(Component.text("Hold your tile", NamedTextColor.YELLOW));
                }
            }
        }
        if (current.danceDropped) return;
        int ticksLeft = current.danceChange - current.tick;
        if (ticksLeft != ArenaLayout.danceWindowTicks(current.danceRound) && ticksLeft % 20 != 0) return;
        String color = current.danceTarget.name().replace("_WOOL", "").replace('_', ' ');
        int seconds = (ticksLeft + 19) / 20;
        Component prompt = Component.text("Stand on " + color + "  •  " + seconds, DANCE_TEXT.get(current.danceTarget));
        for (Player player : remaining(current)) player.sendActionBar(prompt);
    }

    private void updateStatus(Round current) {
        if (current.game == Game.BLOCK_PARTY) return;
        int seconds = (ROUND_LIMIT - current.tick + 19) / 20;
        for (Player player : remaining(current)) {
            String details = current.game == Game.TNT_JUMP
                    ? "Checkpoints " + current.checkpoints.get(player.getUniqueId()) + "/" + RACE_LAST
                    : current.alive.size() + " still playing";
            player.sendActionBar(Component.text(details + "  •  " + seconds + "s", NamedTextColor.GOLD));
        }
    }

    private void eliminate(Round current, Player player) {
        current.alive.remove(player.getUniqueId());
        player.getInventory().clear();
        player.setGameMode(GameMode.SPECTATOR);
        player.teleport(gallery(current));
        player.setVelocity(new Vector());
        player.sendMessage(Component.text("You are out. Watch the rest of the round or use /leave.", NamedTextColor.YELLOW));
    }

    private Location gallery(Round current) {
        return new Location(world, current.game.originX() + 0.5, PLATFORM_Y + 1, -5.5, 0, 23);
    }

    private List<Player> remaining(Round current) {
        return current.alive.stream().map(current.players::get).toList();
    }

    private void result(Round current, List<Player> winners) {
        current.completeAt = current.tick + RESULTS_TIME;
        String message = winners.isEmpty() ? "Draw" : String.join(" & ", winners.stream().map(Player::getName).toList())
                + (winners.size() == 1 ? " wins!" : " tie!");
        title(current, Component.text(message, NamedTextColor.GOLD), Component.text(current.game.title));
        if (current.players.isEmpty()) cleanup(true);
    }

    private void title(Round current, Component title, Component subtitle) {
        for (Player player : current.players.values()) {
            player.showTitle(Title.title(title, subtitle, TITLE_TIMES));
        }
    }

    private void cleanup(boolean notify) {
        if (clock != null) {
            clock.cancel();
            clock = null;
        }
        Round ended = round;
        round = null;
        if (ended == null) return;
        for (Player player : ended.players.values()) {
            if (player.isOnline()) resetPlayer(player);
        }
        if (notify) ended.finished.run();
    }

    private void resetPlayer(Player player) {
        player.getInventory().clear();
        player.setGameMode(GameMode.ADVENTURE);
        player.setCollidable(true);
        player.setVelocity(new Vector());
        player.setFallDistance(0);
    }

    private void place(Game game, Tile tile, Material material) {
        block(game.originX() + tile.x(), tile.y(), tile.z()).setType(material, false);
    }

    private Block block(int x, int y, int z) {
        return world.getBlockAt(x, y, z);
    }

    private boolean isArena(World candidate) {
        return world != null && world.equals(candidate);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (!isArena(event.getBlock().getWorld())) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        Block block = event.getBlock();
        if (round == null || round.game != Game.SPLEEF || !canPlay(player)
                || player.getInventory().getItemInMainHand().getType() != Material.DIAMOND_SHOVEL) return;
        Cell cell = new Cell(block.getX(), block.getY(), block.getZ());
        if (block.getType() == Material.SNOW_BLOCK && round.snow.remove(cell)) {
            block.setType(Material.AIR, false);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (isArena(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (isArena(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFoodChange(FoodLevelChangeEvent event) {
        if (isArena(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (isArena(event.getDamager().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplosion(EntityExplodeEvent event) {
        if (isArena(event.getLocation().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        if (isArena(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (isArena(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (isArena(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityInteract(PlayerInteractEntityEvent event) {
        if (isArena(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!isArena(player.getWorld())) return;
        if (round != null && round.game == Game.SPLEEF && canPlay(player)
                && event.getAction() == Action.LEFT_CLICK_BLOCK
                && event.getClickedBlock().getType() == Material.SNOW_BLOCK) return;
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND || round == null || round.game != Game.TNT_JUMP
                || !canPlay(player) || event.getItem() == null || event.getItem().getType() != Material.FIRE_CHARGE
                || (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK)) return;
        Location here = player.getLocation();
        if (!player.isOnGround() || !onTop(here, FLOOR) || round.blasts.containsKey(player.getUniqueId())) return;
        int stage = ArenaLayout.raceStage(here.getX() - round.game.originX(), here.getZ());
        if (stage < 0 || stage == RACE_LAST || stage != round.checkpoints.get(player.getUniqueId())) return;
        double destination = (stage + 1) * ArenaLayout.RACE_SPACING + 0.5;
        round.blasts.put(player.getUniqueId(), new Blast(destination, round.tick + 22));
        player.setVelocity(new Vector(0, 0.76, 0.78));
        world.spawnParticle(Particle.EXPLOSION, here, 1);
        world.playSound(here, Sound.ENTITY_GENERIC_EXPLODE, 0.8f, 1.25f);
    }

    private boolean canPlay(Player player) {
        return round.tick >= 0 && round.completeAt == Integer.MAX_VALUE && round.alive.contains(player.getUniqueId());
    }

    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (isArena(event.getPlayer().getWorld()) && event.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpectate(PlayerStartSpectatingEntityEvent event) {
        if (isArena(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        leave(event.getPlayer());
    }
}
