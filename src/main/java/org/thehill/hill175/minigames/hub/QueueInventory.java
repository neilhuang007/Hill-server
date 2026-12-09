package org.thehill.hill175.minigames.hub;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;

final class QueueInventory {
    static final int SLOT = 8;
    private final NamespacedKey original;
    private final NamespacedKey exit;
    private final NamespacedKey reconnect;

    QueueInventory(JavaPlugin plugin) {
        original = new NamespacedKey(plugin, "minigame_queue_contents");
        exit = new NamespacedKey(plugin, "minigame_queue_exit");
        reconnect = new NamespacedKey(plugin, "minigame_queue_reconnect");
    }

    void equip(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        if (data.has(original, PersistentDataType.BYTE_ARRAY)) return;
        PlayerInventory inventory = player.getInventory();
        ItemStack[] current = inventory.getContents();
        byte[] snapshot = capture(player, current);
        ItemStack barrier = new ItemStack(Material.BARRIER);
        barrier.editMeta(meta -> {
            meta.displayName(Component.text("Exit Queue", NamedTextColor.RED).decoration(TextDecoration.ITALIC, false));
            meta.getPersistentDataContainer().set(exit, PersistentDataType.BYTE, (byte) 1);
        });
        data.set(original, PersistentDataType.BYTE_ARRAY, snapshot);
        ItemStack[] queueContents = new ItemStack[current.length];
        queueContents[SLOT] = barrier;
        inventory.setContents(queueContents);
        player.setItemOnCursor(null);
        inventory.setHeldItemSlot(SLOT);
        // The snapshot and replacement live in the same player data save.
        player.saveData();
    }

    boolean recover(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        byte[] snapshot = data.get(original, PersistentDataType.BYTE_ARRAY);
        if (snapshot == null) return false;
        apply(player, snapshot);
        data.remove(original);
        return true;
    }

    void saveForReconnect(Player player) {
        player.getPersistentDataContainer().set(reconnect, PersistentDataType.BYTE_ARRAY,
                capture(player, player.getInventory().getContents()));
        player.saveData();
    }

    void restoreAfterSignIn(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        byte[] snapshot = data.get(reconnect, PersistentDataType.BYTE_ARRAY);
        if (snapshot == null) return;
        apply(player, snapshot);
        data.remove(reconnect);
        player.saveData();
    }

    private static byte[] capture(Player player, ItemStack[] inventory) {
        ItemStack[] all = Arrays.copyOf(inventory, inventory.length + 1);
        all[inventory.length] = player.getItemOnCursor();
        byte[] contents = ItemStack.serializeItemsAsBytes(all);
        byte[] snapshot = Arrays.copyOf(contents, contents.length + 1);
        snapshot[contents.length] = (byte) player.getInventory().getHeldItemSlot();
        return snapshot;
    }

    private static void apply(Player player, byte[] snapshot) {
        ItemStack[] all = ItemStack.deserializeItemsFromBytes(Arrays.copyOf(snapshot, snapshot.length - 1));
        PlayerInventory inventory = player.getInventory();
        inventory.setContents(Arrays.copyOf(all, all.length - 1));
        player.setItemOnCursor(all[all.length - 1]);
        inventory.setHeldItemSlot(snapshot[snapshot.length - 1]);
    }

    boolean isExit(ItemStack item) {
        return item != null && item.getType() == Material.BARRIER && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(exit, PersistentDataType.BYTE);
    }
}
