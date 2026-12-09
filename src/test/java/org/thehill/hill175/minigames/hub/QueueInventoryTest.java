package org.thehill.hill175.minigames.hub;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueueInventoryTest {
    @Test
    void substitutesOnlyTheBarrierAndRestoresEveryInventorySlotAndTheCursor() {
        Fixture player = new Fixture();
        ItemStack[] original = player.contents.clone();
        ItemStack cursor = player.cursor;

        try (var serialization = fakeSerialization(); var construction = fakeBarrier()) {
            var inventory = new QueueInventory(player.plugin);
            inventory.equip(player.player);

            ItemStack[] queueContents = new ItemStack[original.length];
            queueContents[QueueInventory.SLOT] = construction.constructed().getFirst();
            assertArrayEquals(queueContents, player.contents);
            assertEquals(QueueInventory.SLOT, player.heldSlot);
            assertNull(player.cursor);
            verify(player.player).saveData();

            assertTrue(inventory.recover(player.player));
            assertFalse(inventory.recover(player.player));
            assertArrayEquals(original, player.contents);
            assertSame(cursor, player.cursor);
            assertEquals(3, player.heldSlot);
        }
    }

    @Test
    void restoresPersistedGearAfterRestartAndTheAuthenticationInventoryReset() {
        Fixture player = new Fixture();
        ItemStack[] original = player.contents.clone();
        ItemStack cursor = player.cursor;

        try (var serialization = fakeSerialization(); var construction = fakeBarrier()) {
            new QueueInventory(player.plugin).equip(player.player);

            var restarted = new QueueInventory(player.plugin);
            assertTrue(restarted.recover(player.player));
            restarted.saveForReconnect(player.player);
            player.contents = new ItemStack[original.length];
            player.cursor = null;
            player.heldSlot = 0;

            restarted.restoreAfterSignIn(player.player);
            assertArrayEquals(original, player.contents);
            assertSame(cursor, player.cursor);
            assertEquals(3, player.heldSlot);
            assertTrue(player.savedTags.isEmpty());
        }
    }

    // Paper's item byte codec needs a running server. This round trip keeps the test focused
    // on which slots the queue captures and what happens across the two recovery stages.
    private static MockedStatic<ItemStack> fakeSerialization() {
        MockedStatic<ItemStack> codec = mockStatic(ItemStack.class);
        List<ItemStack[]> data = new ArrayList<>();
        codec.when(() -> ItemStack.serializeItemsAsBytes(any(ItemStack[].class))).thenAnswer(call -> {
            data.add(((ItemStack[]) call.getArgument(0)).clone());
            return ByteBuffer.allocate(Integer.BYTES).putInt(data.size() - 1).array();
        });
        codec.when(() -> ItemStack.deserializeItemsFromBytes(any(byte[].class))).thenAnswer(call ->
                data.get(ByteBuffer.wrap(call.getArgument(0)).getInt()).clone());
        return codec;
    }

    private static MockedConstruction<ItemStack> fakeBarrier() {
        return mockConstruction(ItemStack.class, (item, context) ->
                assertEquals(List.of(Material.BARRIER), context.arguments()));
    }

    private static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Player player = mock(Player.class);
        final Map<NamespacedKey, byte[]> savedTags = new HashMap<>();
        ItemStack[] contents = new ItemStack[41];
        ItemStack cursor = mock(ItemStack.class);
        int heldSlot = 3;

        Fixture() {
            when(plugin.namespace()).thenReturn("hill175");
            PlayerInventory inventory = mock(PlayerInventory.class);
            PersistentDataContainer tags = mock(PersistentDataContainer.class);
            when(player.getInventory()).thenReturn(inventory);
            when(player.getPersistentDataContainer()).thenReturn(tags);
            for (int slot : new int[]{0, 8, 17, 36, 37, 38, 39, 40}) contents[slot] = mock(ItemStack.class);
            when(inventory.getContents()).thenAnswer(call -> contents.clone());
            doAnswer(call -> {
                contents = ((ItemStack[]) call.getArgument(0)).clone();
                return null;
            }).when(inventory).setContents(any(ItemStack[].class));
            when(inventory.getHeldItemSlot()).thenAnswer(call -> heldSlot);
            doAnswer(call -> {
                heldSlot = call.getArgument(0);
                return null;
            }).when(inventory).setHeldItemSlot(anyInt());
            when(player.getItemOnCursor()).thenAnswer(call -> cursor);
            doAnswer(call -> {
                cursor = call.getArgument(0);
                return null;
            }).when(player).setItemOnCursor(nullable(ItemStack.class));
            when(tags.has(any(), eq(PersistentDataType.BYTE_ARRAY))).thenAnswer(call ->
                    savedTags.containsKey(call.getArgument(0)));
            when(tags.get(any(), eq(PersistentDataType.BYTE_ARRAY))).thenAnswer(call ->
                    savedTags.get(call.getArgument(0)));
            doAnswer(call -> {
                savedTags.put(call.getArgument(0), call.getArgument(2));
                return null;
            }).when(tags).set(any(), eq(PersistentDataType.BYTE_ARRAY), any(byte[].class));
            doAnswer(call -> {
                savedTags.remove(call.getArgument(0));
                return null;
            }).when(tags).remove(any());
        }
    }
}
