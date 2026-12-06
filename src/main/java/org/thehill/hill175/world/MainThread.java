package org.thehill.hill175.world;

import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

/** Hands work back to the Paper server thread. Tests substitute an inline implementation. */
interface MainThread {
    /** Runs the task now when already on the server thread, otherwise on the next tick. */
    void execute(Runnable task);

    /** Runs the task on the server thread after the given number of ticks. */
    void executeLater(Runnable task, long ticks);

    static MainThread paper(JavaPlugin plugin) {
        return new MainThread() {
            @Override
            public void execute(Runnable task) {
                if (Bukkit.isPrimaryThread()) {
                    task.run();
                    return;
                }
                schedule(() -> Bukkit.getScheduler().runTask(plugin, task));
            }

            @Override
            public void executeLater(Runnable task, long ticks) {
                schedule(() -> Bukkit.getScheduler().runTaskLater(plugin, task, Math.max(1L, ticks)));
            }

            private void schedule(Runnable scheduling) {
                if (!plugin.isEnabled()) {
                    return;
                }
                try {
                    scheduling.run();
                } catch (IllegalPluginAccessException exception) {
                    // The plugin is shutting down; abandoned work must not touch worlds.
                }
            }
        };
    }
}
