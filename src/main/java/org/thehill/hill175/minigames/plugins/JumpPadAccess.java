package org.thehill.hill175.minigames.plugins;

import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * JumpPad treats every gold plate as a launcher and grants its permission to everyone by default.
 * Hill withdraws the permission everywhere except the TNT Jump worlds.
 */
public final class JumpPadAccess implements Listener, AutoCloseable {
    private static final String PERMISSION = "jumppad.use";
    private final JavaPlugin plugin;
    private final Map<UUID, PermissionAttachment> attachments = new HashMap<>();
    private final Predicate<World> launchWorlds;

    public JumpPadAccess(JavaPlugin plugin, Predicate<World> launchWorlds) {
        this.plugin = plugin;
        this.launchWorlds = launchWorlds;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getOnlinePlayers().forEach(player -> update(player, player.getWorld()));
    }

    private void update(Player player, World world) {
        PermissionAttachment attachment = attachments.computeIfAbsent(player.getUniqueId(), id -> player.addAttachment(plugin));
        attachment.setPermission(PERMISSION, launchWorlds.test(world));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        update(event.getPlayer(), event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        update(event.getPlayer(), event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        update(event.getPlayer(), event.getRespawnLocation().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        PermissionAttachment attachment = attachments.remove(event.getPlayer().getUniqueId());
        if (attachment != null) attachment.remove();
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        attachments.values().forEach(PermissionAttachment::remove);
        attachments.clear();
    }
}
