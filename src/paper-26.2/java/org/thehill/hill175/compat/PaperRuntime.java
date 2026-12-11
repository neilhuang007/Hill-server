package org.thehill.hill175.compat;

import org.bukkit.Server;
import org.bukkit.World;

import java.io.IOException;

public final class PaperRuntime {
    private PaperRuntime() {}

    public static void requirePrivateCommands(Server server) throws IOException {
        if (server.spigot().getSpigotConfig().getBoolean("commands.log", true)) {
            throw new IOException("Sensitive authentication requires commands.log=false in spigot.yml.");
        }
    }

    public static boolean hasSavedTerrain(World world, int chunkX, int chunkZ) {
        return world.isChunkGenerated(chunkX, chunkZ);
    }
}
