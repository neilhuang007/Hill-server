package org.thehill.hill175.minigames.hub;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.thehill.hill175.ui.InstructionText;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** A chat button and a hotbar paper that send a player straight back into the game they just left. */
final class PlayAgainOffer {
    private static final int SLOT = 4;
    private static final long EXPIRY_TICKS = 20L * 30;

    private record Offer(Minigame game, BukkitTask expiry) {}

    private final JavaPlugin plugin;
    private final NamespacedKey marker;
    private final Map<UUID, Offer> offers = new HashMap<>();

    PlayAgainOffer(JavaPlugin plugin) {
        this.plugin = plugin;
        marker = new NamespacedKey(plugin, "play_again");
    }

    static void giveTicket(Player player, ItemStack ticket) {
        PlayerInventory inventory = player.getInventory();
        ItemStack preferred = inventory.getItem(SLOT);
        if (preferred == null || preferred.isEmpty()) inventory.setItem(SLOT, ticket);
        else inventory.addItem(ticket);
    }

    void offer(Player player, Minigame game) {
        withdraw(player);
        giveTicket(player, item(game));
        player.sendMessage(Component.text(game.title + " is over. ", NamedTextColor.GRAY).append(button(game)));
        BukkitTask expiry = plugin.getServer().getScheduler().runTaskLater(plugin, () -> withdraw(player), EXPIRY_TICKS);
        offers.put(player.getUniqueId(), new Offer(game, expiry));
    }

    /** Removes the paper and returns the game that was on offer, if any. */
    Optional<Minigame> withdraw(Player player) {
        Offer offer = offers.remove(player.getUniqueId());
        if (offer != null) offer.expiry().cancel();
        removeItems(player);
        return Optional.ofNullable(offer).map(Offer::game);
    }

    Optional<Minigame> gameOf(ItemStack item) {
        if (item == null || item.getType() != Material.PAPER || !item.hasItemMeta()) return Optional.empty();
        String id = item.getItemMeta().getPersistentDataContainer().get(marker, PersistentDataType.STRING);
        return id == null ? Optional.empty() : Minigame.find(id);
    }

    /** Clears the paper left in saved player data by a crash or an interrupted shutdown. */
    void removeItems(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (gameOf(inventory.getItem(slot)).isPresent()) inventory.setItem(slot, null);
        }
    }

    void close() {
        offers.values().forEach(offer -> offer.expiry().cancel());
        offers.clear();
        plugin.getServer().getOnlinePlayers().forEach(this::removeItems);
    }

    private ItemStack item(Minigame game) {
        ItemStack paper = new ItemStack(Material.PAPER);
        paper.editMeta(meta -> {
            meta.displayName(Component.text("Play Again: " + game.title, NamedTextColor.GREEN)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(InstructionText.text("Right-click to play again!", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false)));
            meta.getPersistentDataContainer().set(marker, PersistentDataType.STRING, game.id);
        });
        return paper;
    }

    private static Component button(Minigame game) {
        return Component.text("[Play Again]", NamedTextColor.GREEN, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/play " + game.id))
                .hoverEvent(HoverEvent.showText(Component.text("Click to play " + game.title + " again!", NamedTextColor.YELLOW)));
    }
}
