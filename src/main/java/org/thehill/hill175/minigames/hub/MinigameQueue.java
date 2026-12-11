package org.thehill.hill175.minigames.hub;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.thehill.hill175.minigames.plugins.GameLauncher;
import org.thehill.hill175.ui.InstructionText;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Level;

/**
 * The hub queue. Players wait in the hub with a Leave Queue dye and an action bar. Every second the queue sends
 * waiting players into an arena that is counting down, or a whole batch into an idle arena once enough are waiting.
 */
final class MinigameQueue implements AutoCloseable {
    private static final long PERIOD_TICKS = 20L;
    private static final String SEPARATOR = " · ";

    /** Puts one queued player into a game; the queue keeps them waiting when the join fails. */
    @FunctionalInterface
    interface Entrance {
        GameLauncher.JoinResult send(Player player, Minigame game, GameLauncher.Opening opening);
    }

    private final JavaPlugin plugin;
    private final Map<Minigame, GameLauncher> launchers;
    private final Predicate<Player> eligible;
    private final Entrance entrance;
    private final QueueRoster roster = new QueueRoster();
    private final LeaveQueueItem ticket;
    private final Map<UUID, String> failures = new HashMap<>();
    private final BukkitTask task;

    MinigameQueue(JavaPlugin plugin, Map<Minigame, GameLauncher> launchers, Predicate<Player> eligible, Entrance entrance) {
        this.plugin = plugin;
        this.launchers = launchers;
        this.eligible = eligible;
        this.entrance = entrance;
        ticket = new LeaveQueueItem(plugin);
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, PERIOD_TICKS, PERIOD_TICKS);
    }

    Optional<Minigame> gameOf(Player player) {
        return roster.gameOf(player.getUniqueId());
    }

    boolean holds(Player player, Minigame game) {
        return gameOf(player).filter(game::equals).isPresent();
    }

    int size(Minigame game) {
        return roster.size(game);
    }

    /** The game whose queue the item leaves, or empty when the item is not a Leave Queue dye. */
    Optional<Minigame> ticketGame(ItemStack item) {
        return ticket.gameOf(item);
    }

    void enqueue(Player player, Minigame game) {
        if (holds(player, game)) {
            HubMinigames.tell(player, "You are already in the " + game.title + " queue. Right-click Leave Queue or use /leave to leave it.",
                    NamedTextColor.YELLOW);
            return;
        }
        leave(player);
        roster.add(player.getUniqueId(), game);
        ticket.give(player, game);
        int minimum = minimum(game);
        HubMinigames.tell(player, "You joined the " + game.title + " queue. You'll be sent in when " + minimum + " players are ready.",
                NamedTextColor.GREEN);
        Component announcement = Component.text().color(InstructionText.BODY)
                .append(Component.text(player.getName(), NamedTextColor.WHITE))
                .append(Component.text(" joined the ")).append(InstructionText.action(game.title))
                .append(Component.text(" queue (")).append(InstructionText.value(roster.size(game) + "/" + minimum))
                .append(Component.text(")")).build();
        members(game).forEach(member -> member.sendMessage(announcement));
    }

    /** Takes the player out of their queue and says so. False when they were not queued. */
    boolean leave(Player player) {
        Optional<Minigame> game = gameOf(player);
        if (game.isEmpty()) return false;
        remove(player);
        HubMinigames.tell(player, "You left the " + game.get().title + " queue.", NamedTextColor.YELLOW);
        return true;
    }

    /** Takes the player out of their queue without a word, as when they are sent into a game or log off. */
    void remove(Player player) {
        UUID playerId = player.getUniqueId();
        failures.remove(playerId);
        if (roster.remove(playerId)) ticket.remove(player);
    }

    /** Takes the dye out of the inventory for a moment, such as while a game plugin saves the inventory on joining. */
    void clearTicket(Player player) {
        ticket.remove(player);
    }

    void restoreTicket(Player player) {
        gameOf(player).ifPresent(game -> ticket.give(player, game));
    }

    @Override
    public void close() {
        task.cancel();
        plugin.getServer().getOnlinePlayers().forEach(ticket::remove);
        roster.clear();
        failures.clear();
    }

    private int minimum(Minigame game) {
        GameLauncher launcher = launchers.get(game);
        return launcher == null ? 1 : launcher.minPlayers();
    }

    private void tick() {
        for (Minigame game : roster.games()) {
            try {
                serve(game);
            } catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().log(Level.WARNING, "Could not run the " + game.title + " queue.", failure);
            }
        }
    }

    private void serve(Minigame game) {
        GameLauncher launcher = launchers.get(game);
        if (launcher == null || !launcher.available()) {
            dismiss(game);
            return;
        }
        dispatch(game, launcher);
        showStatus(game, launcher);
    }

    private void dismiss(Minigame game) {
        for (Player member : members(game)) {
            remove(member);
            HubMinigames.tell(member, game.title + " is unavailable right now, so you left the queue.", NamedTextColor.YELLOW);
        }
    }

    private void dispatch(Minigame game, GameLauncher launcher) {
        List<Player> waiting = members(game).stream().filter(eligible).toList();
        if (waiting.isEmpty()) return;
        launcher.startingArena().or(() -> launcher.idleArena(waiting.size()))
                .ifPresent(opening -> sendBatch(game, waiting, opening));
    }

    /** Sends the waiting players in order until the arena is full. The first refusal ends the batch for this tick. */
    private void sendBatch(Minigame game, List<Player> waiting, GameLauncher.Opening opening) {
        for (Player player : waiting) {
            if (opening.seats() <= 0 || !send(game, player, opening)) return;
        }
    }

    private boolean send(Minigame game, Player player, GameLauncher.Opening opening) {
        if (!failures.containsKey(player.getUniqueId())) {
            HubMinigames.tell(player, "Sending you to " + game.title + "...", NamedTextColor.GREEN);
        }
        GameLauncher.JoinResult result = entrance.send(player, game, opening);
        if (result.joined()) {
            remove(player);
            return true;
        }
        if (holds(player, game)) reportFailure(player, result.message());
        return false;
    }

    private void reportFailure(Player player, String reason) {
        String previous = failures.put(player.getUniqueId(), reason);
        if (!reason.equals(previous)) HubMinigames.tell(player, reason, NamedTextColor.YELLOW);
    }

    private void showStatus(Minigame game, GameLauncher launcher) {
        List<Player> waiting = members(game);
        if (waiting.isEmpty()) return;
        Component bar = statusBar(game, waiting.size(), launcher.minPlayers(), launcher.hasIdleArena());
        waiting.forEach(player -> player.sendActionBar(bar));
    }

    private static Component statusBar(Minigame game, int queued, int minimum, boolean roundCanForm) {
        String wait = roundCanForm ? "waiting for players" : "waiting for the current round to end";
        return Component.text().color(InstructionText.BODY).append(InstructionText.action(game.title))
                .append(Component.text(SEPARATOR + "Queued ")).append(InstructionText.value(Integer.toString(queued)))
                .append(Component.text(SEPARATOR + "Minimum ")).append(InstructionText.value(Integer.toString(minimum)))
                .append(Component.text(SEPARATOR + wait)).build();
    }

    /** The queue's players who are still online, oldest first. Anyone who has gone offline is dropped. */
    private List<Player> members(Minigame game) {
        List<Player> online = new ArrayList<>();
        for (UUID playerId : roster.members(game)) {
            Player player = plugin.getServer().getPlayer(playerId);
            if (player != null) online.add(player);
            else forget(playerId);
        }
        return online;
    }

    private void forget(UUID playerId) {
        roster.remove(playerId);
        failures.remove(playerId);
    }
}
