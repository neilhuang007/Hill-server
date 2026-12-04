package org.thehill.hill175.auth;

import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** Shows the directory name only to verified players who can currently see its owner. */
final class SchoolNameplates {
    private final JavaPlugin plugin;
    private final Function<Player, Component> verifiedName;
    private final Map<UUID, Plate> plates = new HashMap<>();
    private int ticks;

    SchoolNameplates(JavaPlugin plugin, Function<Player, Component> verifiedName) {
        this.plugin = plugin;
        this.verifiedName = verifiedName;
    }

    void tick() {
        if (++ticks % 3 != 0) return;
        for (Player subject : plugin.getServer().getOnlinePlayers()) {
            Component name = verifiedName.apply(subject);
            if (name == null || subject.isDead() || subject.isSneaking() || subject.isInvisible()
                    || subject.getGameMode() == GameMode.SPECTATOR) {
                removePlate(subject);
                continue;
            }
            Set<Player> viewers = new HashSet<>(subject.getTrackedBy());
            viewers.removeIf(viewer -> viewer.equals(subject) || !viewer.canSee(subject) || verifiedName.apply(viewer) == null);
            if (viewers.isEmpty()) {
                removePlate(subject);
                continue;
            }
            Location position = subject.getLocation().add(0, subject.getHeight() + 0.28, 0);
            position.setYaw(0);
            position.setPitch(0);
            Plate plate = plates.get(subject.getUniqueId());
            if (plate == null || !plate.display.isValid() || plate.display.getWorld() != position.getWorld()) {
                removePlate(subject);
                TextDisplay display = subject.getWorld().spawn(position, TextDisplay.class, entity -> {
                    entity.setVisibleByDefault(false);
                    entity.setPersistent(false);
                    entity.setGravity(false);
                    entity.setInvulnerable(true);
                    entity.setBillboard(Display.Billboard.CENTER);
                    entity.setTeleportDuration(3);
                    entity.text(name);
                });
                plate = new Plate(display, new HashSet<>());
                plates.put(subject.getUniqueId(), plate);
            }
            TextDisplay display = plate.display;
            for (Player previous : plate.viewers) {
                if (!viewers.contains(previous)) previous.hideEntity(plugin, display);
            }
            if (!name.equals(display.text())) display.text(name);
            if (display.getLocation().distanceSquared(position) > 0.0001) display.teleport(position);
            for (Player viewer : viewers) {
                if (!plate.viewers.contains(viewer)) viewer.showEntity(plugin, display);
            }
            plate.viewers.clear();
            plate.viewers.addAll(viewers);
        }
    }

    void removePlayer(Player player) {
        removePlate(player);
        for (Plate plate : plates.values()) {
            if (plate.viewers.remove(player)) player.hideEntity(plugin, plate.display);
        }
    }

    private void removePlate(Player player) {
        Plate plate = plates.remove(player.getUniqueId());
        if (plate != null) plate.display.remove();
    }

    void clear() {
        for (Plate plate : plates.values()) plate.display.remove();
        plates.clear();
    }

    private record Plate(TextDisplay display, Set<Player> viewers) {}
}
