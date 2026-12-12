package org.thehill.hill175.competition;

import com.destroystokyo.paper.event.brigadier.AsyncPlayerSendCommandsEvent;
import com.mojang.brigadier.tree.RootCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.thehill.hill175.blueprint.BlueprintService;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;
import org.thehill.hill175.replay.BuildRecorder;
import org.thehill.hill175.replay.IncidentReplayService;
import org.thehill.hill175.undo.CampusUndoService;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CampusBuildCommandsTest {
    private final Player player = mock(Player.class);
    private final World world = mock(World.class);
    private final CompetitionModule competition = mock(CompetitionModule.class);
    private final BlueprintService blueprint = mock(BlueprintService.class);
    private final CampusUndoService undo = mock(CampusUndoService.class);
    private final BuildRecorder recorder = mock(BuildRecorder.class);
    private final IncidentReplayService incidents = mock(IncidentReplayService.class);
    private final CampusBuildCommands commands = new CampusBuildCommands(competition, blueprint, undo, recorder, incidents);
    private final Entry campus = new Entry(UUID.randomUUID(), Category.PEOPLE, Set.of("builder"), "home",
            new BuildRegion("home", -32, -64, -32, 32, 319, 32), 0);

    @BeforeEach
    void enterCampus() {
        when(player.getName()).thenReturn("Builder");
        when(player.isOnline()).thenReturn(true);
        when(player.getWorld()).thenReturn(world);
        when(world.getName()).thenReturn("home");
        when(world.getMinHeight()).thenReturn(-64);
        when(world.getMaxHeight()).thenReturn(320);
        when(player.getGameMode()).thenReturn(GameMode.CREATIVE);
        when(player.getLocation()).thenReturn(new Location(world, -1.2, 79.7, 4.1));
        when(competition.editableOwnedCampus(player)).thenReturn(Optional.of(campus));
    }

    @Test
    @SuppressWarnings("unchecked")
    void suggestionsAreScopedAndNeverAuthorizeLaterCommands() {
        AsyncPlayerSendCommandsEvent<CommandSourceStack> event = mock(AsyncPlayerSendCommandsEvent.class);
        var root = new RootCommandNode<CommandSourceStack>();
        when(event.getPlayer()).thenReturn(player);
        when(event.getCommandNode()).thenReturn(root);
        when(event.isAsynchronous()).thenReturn(true);
        commands.onCommands(event);
        verifyNoInteractions(competition);
        when(event.isAsynchronous()).thenReturn(false);
        commands.onCommands(event);
        assertNotNull(root.getChild("give").getChild("@s"));
        assertNotNull(root.getChild("give").getChild("Builder"));
        assertNull(root.getChild("give").getChild("@a"));
        assertNotNull(root.getChild("setblock"));

        when(competition.editableOwnedCampus(player)).thenReturn(Optional.empty());
        var guestRoot = new RootCommandNode<CommandSourceStack>();
        when(event.getCommandNode()).thenReturn(guestRoot);
        commands.onCommands(event);
        assertTrue(guestRoot.getChildren().isEmpty());
        run("/give @s glass");
        run("/setblock ~ ~2 ~ glass");
        verify(player, never()).getInventory();
        verifyNoInteractions(blueprint, undo, recorder, incidents);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/give", "/give Guest dirt", "/give @a dirt", "/give @p glass", "/give @s stone 0",
            "/give @s glass 100", "/give @s stone[foo=1]", "/give @s custom:stone", "/give @s stone 2 extra",
            "/setblock", "/setblock ~ ~ ~ stone destroy", "/setblock ~ ~ ~ stone{foo:1}",
            "/setblock ~-2147483648 ~ ~ stone", "/setblock 1.5 5 0 stone"})
    void malformedCommandsAndOtherRecipientsNeverReachAnEdit(String command) {
        run(command);
        verify(player, never()).getInventory();
        verify(world, never()).getBlockAt(any(Location.class));
        verifyNoInteractions(blueprint, undo, recorder, incidents);
    }

    @Test
    void rejectsOutsideTargetsAndDoesNotLoadRemoteChunks() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.createBlockData("glass")).thenReturn(mock(BlockData.class));
            run("/setblock 33 64 0 glass");
            run("/setblock ~ 320 ~ glass");
            verify(competition, never()).mayBuild(any(), any());
            run("/setblock ~ ~2 ~ glass");
            verify(world, never()).isChunkLoaded(anyInt(), anyInt());
            when(competition.mayBuild(eq(player), any(Location.class))).thenReturn(true);
            run("/setblock ~ ~2 ~ glass");
            verify(world).isChunkLoaded(-1, 0);
            verify(world, never()).getBlockAt(any(Location.class));
            verifyNoInteractions(blueprint, undo, recorder, incidents);
        }
    }

    @Test
    void preservesOccupiedSpacesStoredDataAndLockedCampuses() {
        Block block = target();
        BlockState before = mock(BlockState.class);
        when(before.getType()).thenReturn(Material.AIR);
        BlockData data = glass();
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.createBlockData("glass")).thenReturn(data);
            run("/setblock -2 81 4 glass keep");
            verify(block, never()).getState();
            when(block.getState()).thenReturn(mock(TileState.class));
            when(block.getState().getType()).thenReturn(Material.CHEST);
            run("/setblock -2 81 4 glass replace");
            verifyNoInteractions(blueprint);
            when(block.getState()).thenReturn(before);
            when(before.getBlockData()).thenReturn(mock(BlockData.class));
            run("/setblock -2 81 4 glass");
            verify(blueprint).changed(world, -2, 4);
            verify(block, never()).setBlockData(any(), anyBoolean());
            verifyNoInteractions(undo, recorder, incidents);
        }
    }

    @Test
    void recordsTheOriginalBlockBeforeWritingAndSupportsUndoAndReplay() {
        Block block = target();
        BlockData data = glass();
        BlockState before = mock(BlockState.class);
        BlockData air = mock(BlockData.class);
        when(before.getType()).thenReturn(Material.AIR);
        when(before.getBlockData()).thenReturn(air);
        when(air.getAsString()).thenReturn("minecraft:air");
        when(block.getState()).thenReturn(before);
        when(block.getBlockData()).thenReturn(data);
        when(block.getType()).thenReturn(Material.GLASS);
        when(blueprint.changed(world, -2, 4)).thenReturn(true);
        BuildRecorder.EditCapture capture = mock(BuildRecorder.EditCapture.class);
        when(recorder.prepareWorldEdit(player, world)).thenReturn(capture);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.createBlockData("minecraft:glass")).thenReturn(data);
            run("/setblock ~ ~2 ~ minecraft:glass");
        }
        var order = inOrder(blueprint, capture, block, undo, incidents);
        order.verify(blueprint).changed(world, -2, 4);
        order.verify(capture).beforeWrite(-2, 4);
        order.verify(block).setBlockData(data, false);
        order.verify(undo).recordReplacement(player, before);
        order.verify(capture).successful(-2, 81, 4, "minecraft:air", "minecraft:glass");
        order.verify(incidents).recordReplacement(player, before, Material.GLASS);
    }

    private void run(String message) {
        var event = mock(PlayerCommandPreprocessEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.getMessage()).thenReturn(message);
        commands.onCommand(event);
        verify(event).setCancelled(true);
    }

    private Block target() {
        Block block = mock(Block.class);
        Location target = new Location(world, -2, 81, 4);
        when(competition.mayBuild(player, target)).thenReturn(true);
        when(world.isChunkLoaded(-1, 0)).thenReturn(true);
        when(world.getBlockAt(target)).thenReturn(block);
        return block;
    }

    private BlockData glass() {
        Material material = mock(Material.class);
        when(material.getKey()).thenReturn(NamespacedKey.minecraft("glass"));
        BlockData data = mock(BlockData.class);
        when(data.getMaterial()).thenReturn(material);
        when(data.getAsString()).thenReturn("minecraft:glass");
        when(world.isEnabled(any())).thenReturn(true);
        return data;
    }
}
