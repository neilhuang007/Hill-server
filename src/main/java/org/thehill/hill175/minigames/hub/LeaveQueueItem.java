package org.thehill.hill175.minigames.hub;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.ui.InstructionText;

import java.util.List;
import java.util.Optional;

/** The hotbar dye that takes a queued player out of the queue. It shares a slot with the Play Again paper. */
final class LeaveQueueItem {
    private final NamespacedKey marker;

    LeaveQueueItem(JavaPlugin plugin) {
        marker = new NamespacedKey(plugin, "leave_queue");
    }

    void give(Player player, Minigame game) {
        PlayAgainOffer.giveTicket(player, item(game));
    }

    /** The game whose queue this dye leaves, or empty for any other item. */
    Optional<Minigame> gameOf(ItemStack item) {
        if (item == null || item.getType() != Material.RED_DYE || !item.hasItemMeta()) return Optional.empty();
        String id = item.getItemMeta().getPersistentDataContainer().get(marker, PersistentDataType.STRING);
        return id == null ? Optional.empty() : Minigame.find(id);
    }

    /** Clears the dye wherever it sits, including copies left in saved player data by a crash or an interrupted shutdown. */
    void remove(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (gameOf(inventory.getItem(slot)).isPresent()) inventory.setItem(slot, null);
        }
    }

    private ItemStack item(Minigame game) {
        ItemStack dye = new ItemStack(Material.RED_DYE);
        dye.editMeta(meta -> {
            meta.displayName(Component.text("Leave Queue", NamedTextColor.RED).decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(InstructionText.text("Right-click to leave the " + game.title + " queue", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false)));
            meta.getPersistentDataContainer().set(marker, PersistentDataType.STRING, game.id);
        });
        return dye;
    }
}
