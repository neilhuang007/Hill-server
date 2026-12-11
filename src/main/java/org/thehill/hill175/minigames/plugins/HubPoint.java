package org.thehill.hill175.minigames.plugins;

import org.bukkit.Location;

final class HubPoint {
    private static final double TOLERANCE = 0.01;

    private HubPoint() {
    }

    static boolean same(Location current, Location hub) {
        return current != null && current.getWorld() != null && current.getWorld().equals(hub.getWorld())
                && current.distanceSquared(hub) < TOLERANCE;
    }
}
