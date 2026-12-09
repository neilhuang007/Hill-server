package org.thehill.hill175.minigames.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class ArenaEngineTest {
    private record Cell(int x, int y, int z) {}

    private static final class Tester {
        final Player player = mock(Player.class);
        GameMode mode;
        Location location;
        Title title;

        Tester(String name) {
            when(player.getName()).thenReturn(name);
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            when(player.isOnline()).thenReturn(true);
            when(player.isOnGround()).thenReturn(true);
            when(player.getInventory()).thenReturn(mock(PlayerInventory.class));
            when(player.getLocation()).thenAnswer(call -> location);
            when(player.teleport(any(Location.class))).thenAnswer(call -> {
                location = call.getArgument(0, Location.class).clone();
                return true;
            });
            when(player.getWorld()).thenAnswer(call -> location.getWorld());
            when(player.getGameMode()).thenAnswer(call -> mode);
            doAnswer(call -> {
                mode = call.getArgument(0);
                return null;
            }).when(player).setGameMode(any());
            doAnswer(call -> {
                title = call.getArgument(0);
                return null;
            }).when(player).showTitle(any(Title.class));
        }

        Component resultTitle() {
            return title.title();
        }
    }

    private final World world = mock(World.class);
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);
    private final Map<Cell, Block> tiles = new HashMap<>();
    private final Map<Cell, Material> materials = new HashMap<>();
    private final AtomicReference<Runnable> tick = new AtomicReference<>();
    private final AtomicInteger callbacks = new AtomicInteger();
    private MockedStatic<Bukkit> bukkit;
    private ArenaEngine engine;

    @BeforeEach
    void setup() {
        PluginManager manager = mock(PluginManager.class);
        BukkitTask task = mock(BukkitTask.class);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(1L))).thenAnswer(call -> {
            tick.set(call.getArgument(1));
            return task;
        });
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(call -> {
            Cell cell = new Cell(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return tiles.computeIfAbsent(cell, key -> {
                Block block = mock(Block.class);
                when(block.getType()).thenAnswer(ignored -> materials.getOrDefault(key, Material.AIR));
                doAnswer(set -> {
                    materials.put(key, set.getArgument(0));
                    return null;
                }).when(block).setType(any(), eq(false));
                return block;
            });
        });
        engine = new ArenaEngine(plugin, world);
    }

    @AfterEach
    void cleanup() {
        engine.close();
        bukkit.close();
    }

    @Test
    void countdownRestoresTheStartingGridOnceWithoutCorrectingEveryMove() {
        Tester moving = new Tester("Alex");
        Tester stationary = new Tester("Ari");
        engine.start("tnt_run", List.of(moving.player, stationary.player), callbacks::incrementAndGet);
        Location start = moving.location.clone();
        for (int i = 0; i < 59; i++) {
            moving.location.add(0.15, 0, 0);
            advance(1);
        }
        verify(moving.player).teleport(any(Location.class));
        verify(stationary.player).teleport(any(Location.class));

        advance(1);
        assertEquals(start, moving.location);
        verify(moving.player, times(2)).teleport(any(Location.class));
        verify(stationary.player).teleport(any(Location.class));

        moving.location.add(0.15, 0, 0);
        advance(1);
        verify(moving.player, times(2)).teleport(any(Location.class));
    }

    @Test
    void eliminatesFallenPlayersAndReturnsTheGroupExactlyOnce() {
        Tester first = new Tester("Alex");
        Tester second = new Tester("Ari");
        Tester survivor = new Tester("Sam");
        startRun(first, second, survivor);

        fall(first);
        advance(1);
        assertEquals(GameMode.SPECTATOR, first.mode);
        assertEquals(GameMode.ADVENTURE, survivor.mode);
        assertEquals(0, callbacks.get());

        fall(second);
        advance(1);
        assertEquals(GameMode.SPECTATOR, second.mode);
        for (Tester tester : List.of(first, second, survivor)) {
            assertEquals(Component.text("Sam wins!", NamedTextColor.GOLD),
                    tester.resultTitle());
        }
        advance(100);
        assertFalse(engine.playing());
        assertEquals(1, callbacks.get());
        assertEquals(GameMode.ADVENTURE, first.mode);
        assertEquals(GameMode.ADVENTURE, second.mode);
    }

    @Test
    void simultaneousFallsProduceADraw() {
        Tester first = new Tester("Alex");
        Tester second = new Tester("Ari");
        startRun(first, second);

        fall(first);
        fall(second);
        advance(1);

        assertEquals(Component.text("Draw", NamedTextColor.GOLD),
                first.resultTitle());
        assertEquals(first.resultTitle(), second.resultTitle());
        advance(45);
        assertEquals(1, callbacks.get());
    }

    @Test
    void withdrawingPlayersStopsTrackingThemAndEndsTheMatch() {
        Tester first = new Tester("Alex");
        Tester second = new Tester("Ari");
        Tester survivor = new Tester("Sam");
        startRun(first, second, survivor);

        engine.leave(first.player);
        engine.leave(first.player);
        Component withdrawnTitle = first.resultTitle();
        fall(first);
        advance(1);
        assertEquals(GameMode.ADVENTURE, first.mode);
        assertTrue(engine.playing());

        engine.leave(second.player);
        advance(46);
        assertEquals(Component.text("Sam wins!", NamedTextColor.GOLD),
                survivor.resultTitle());
        assertEquals(withdrawnTitle, first.resultTitle());
        assertFalse(engine.playing());
        assertEquals(1, callbacks.get());
    }

    @Test
    void tntRunCrumblesTheStepAfterADelayAndRestoresItForTheNextRound() {
        Tester first = new Tester("Alex");
        Tester second = new Tester("Ari");
        startRun(first, second);

        Cell step = new Cell(first.location.getBlockX(), ArenaLayout.FLOOR, first.location.getBlockZ());
        Cell tnt = new Cell(step.x(), step.y() - 1, step.z());
        Material surface = materials.get(step);
        assertEquals(Material.TNT, materials.get(tnt));
        first.location.setX(step.x() + 1.27);

        advance(24);
        assertEquals(surface, materials.get(step));
        advance(1);
        assertEquals(Material.AIR, materials.get(step));
        assertEquals(Material.AIR, materials.get(tnt));

        engine.leave(first.player);
        engine.leave(second.player);
        advance(1);
        assertEquals(1, callbacks.get());
        startRun(first, second);
        assertEquals(surface, materials.get(step));
        assertEquals(Material.TNT, materials.get(tnt));
    }

    @Test
    void raceRequiresOrderedCheckpointsAndRecoversFallenRunnersAtTheirLastCheckpoint() {
        Tester first = new Tester("Alex");
        Tester second = new Tester("Ari");
        try (var items = mockConstruction(ItemStack.class)) {
            engine.start("tnt_jump", List.of(first.player, second.player), callbacks::incrementAndGet);
            advance(60);
        }

        Component startTitle = first.resultTitle();
        moveToStage(first, ArenaLayout.RACE_LAST);
        advance(1);
        assertEquals(startTitle, first.resultTitle());
        moveToStage(first, 1);
        advance(1);
        fall(first);
        advance(1);
        assertEquals(ArenaLayout.RACE_SPACING + 0.5, first.location.getZ());
        assertEquals(ArenaLayout.FLOOR + 1, first.location.getY());

        for (int stage = 2; stage <= ArenaLayout.RACE_LAST; stage++) {
            moveToStage(first, stage);
            advance(1);
        }
        assertEquals(Component.text("Alex wins!", NamedTextColor.GOLD),
                first.resultTitle());
        advance(45);
        assertEquals(1, callbacks.get());
    }

    private void startRun(Tester... testers) {
        engine.start("tnt_run", List.of(testers).stream().map(tester -> tester.player).toList(), callbacks::incrementAndGet);
        advance(60);
    }

    private void moveToStage(Tester tester, int stage) {
        tester.location = new Location(world, ArenaLayout.Game.TNT_JUMP.originX() + ArenaLayout.raceCenterX(stage) + 0.5,
                ArenaLayout.FLOOR + 1, stage * ArenaLayout.RACE_SPACING + 0.5);
    }

    private void fall(Tester tester) {
        tester.location = tester.location.clone();
        tester.location.setY(ArenaLayout.RUN_BOTTOM - 6);
    }

    private void advance(int count) {
        for (int i = 0; i < count; i++) tick.get().run();
    }
}
