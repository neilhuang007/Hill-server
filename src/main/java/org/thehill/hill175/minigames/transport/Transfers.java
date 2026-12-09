package org.thehill.hill175.minigames.transport;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

final class Transfers {
    static final NamespacedKey COOKIE = new NamespacedKey("hill175", "minigame_ticket");
    private final String javaHost;
    private final int javaPort;
    private final String bedrockHost;
    private final int bedrockPort;
    private final Object floodgate;
    private final Method getPlayer;
    private final Method getXuid;
    private final Method transferPlayer;

    Transfers(JavaPlugin plugin, boolean toHub) {
        String prefix = toHub ? "HILL175_HUB_" : "HILL175_MINIGAMES_";
        Map<String, String> env = System.getenv();
        javaHost = env.getOrDefault(prefix + "JAVA_HOST", "java.thehill.org");
        javaPort = port(env.getOrDefault(prefix + "JAVA_PORT", toHub ? "25565" : "25568"));
        bedrockHost = env.getOrDefault(prefix + "BEDROCK_HOST", "bedrock.thehill.org");
        bedrockPort = port(env.getOrDefault(prefix + "BEDROCK_PORT", toHub ? "19132" : "19133"));
        if (javaHost.isBlank() || bedrockHost.isBlank()) throw new IllegalArgumentException("Missing transfer host");

        var pluginInstance = plugin.getServer().getPluginManager().getPlugin("floodgate");
        if (pluginInstance == null) {
            floodgate = null;
            getPlayer = null;
            getXuid = null;
            transferPlayer = null;
            return;
        }
        try {
            if (!pluginInstance.isEnabled()) throw new IllegalStateException("Floodgate is unavailable");
            var api = Class.forName("org.geysermc.floodgate.api.FloodgateApi", true,
                    pluginInstance.getClass().getClassLoader());
            floodgate = java.util.Objects.requireNonNull(api.getMethod("getInstance").invoke(null));
            getPlayer = api.getMethod("getPlayer", UUID.class);
            getXuid = getPlayer.getReturnType().getMethod("getXuid");
            transferPlayer = api.getMethod("transferPlayer", UUID.class, String.class, int.class);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not initialize Floodgate transfers", error);
        }
    }

    private static int port(String value) {
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid transfer port");
        return port;
    }

    String xuid(UUID id) {
        if (floodgate == null) return null;
        try {
            Object player = getPlayer.invoke(floodgate, id);
            if (player == null) return null;
            String xuid = (String) getXuid.invoke(player);
            if (xuid == null || !xuid.matches("[0-9]{1,20}")) throw new IllegalStateException("Missing Floodgate identity");
            return xuid;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not verify Bedrock identity", error);
        }
    }

    void send(Player player, boolean bedrock) {
        if (!bedrock) {
            player.transfer(javaHost, javaPort);
            return;
        }
        try {
            if (!Boolean.TRUE.equals(transferPlayer.invoke(floodgate, player.getUniqueId(), bedrockHost, bedrockPort))) {
                throw new IllegalStateException("Bedrock client transfer unavailable");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not send Bedrock transfer", error);
        }
    }
}
