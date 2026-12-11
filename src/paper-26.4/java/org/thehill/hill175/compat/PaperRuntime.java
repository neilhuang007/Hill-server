package org.thehill.hill175.compat;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import org.bukkit.Server;
import org.bukkit.World;

import java.io.IOException;

public final class PaperRuntime {
    private PaperRuntime() {}

    public static void requirePrivateCommands(Server server) throws IOException {
        try {
            Class<?> config = Class.forName("io.papermc.paper.configuration.GlobalConfiguration", false, server.getClass().getClassLoader());
            Object logging = config.getField("logging").get(config.getMethod("get").invoke(null));
            if (logging.getClass().getField("commandExecution").getBoolean(logging)) {
                throw new IOException("Sensitive authentication requires logging.command-execution=false in config/paper-global.yml.");
            }
        } catch (ReflectiveOperationException exception) {
            throw new IOException("Cannot verify that player commands are excluded from the server log.", exception);
        }
    }

    public static boolean hasSavedTerrain(World world, int chunkX, int chunkZ) {
        return world.getChunkGenerationState(chunkX, chunkZ) != ChunkGenerationState.NOT_GENERATED;
    }
}
