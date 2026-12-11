package org.thehill.hill175.minigames.plugins;

record ArenaState(String name, boolean enabled, boolean starting, boolean running, boolean regenerating,
                  int players, int capacity, int minPlayers) {
    boolean full() {
        return players >= capacity;
    }

    boolean joinable() {
        return enabled && !running && !regenerating && !full();
    }

    /** Free to host a new round: joinable and not already counting down. */
    boolean idle() {
        return joinable() && !starting;
    }

    int seats() {
        return Math.max(0, capacity - players);
    }
}
