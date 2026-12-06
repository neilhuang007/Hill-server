package org.thehill.hill175.auth;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import io.papermc.paper.connection.PlayerLoginConnection;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Stable profile identifiers for the password protected Java lobby. A username never grants admission. */
final class OfflineJavaProfiles implements Listener {
    private static final Pattern JAVA_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private final JavaPlugin plugin;
    private final Map<String, UUID> reservations;
    private final ConcurrentHashMap<UUID, PlayerLoginConnection> connecting = new ConcurrentHashMap<>();

    OfflineJavaProfiles(JavaPlugin plugin) {
        this.plugin = plugin;
        if (!plugin.getServer().getOperators().isEmpty()) {
            throw new IllegalStateException("Offline Java uses Hill staff roles. A vanilla operator would have permissions before login.");
        }
        var names = new Properties();
        var path = plugin.getDataFolder().toPath().resolve("offline-java-profiles.properties");
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            names.load(reader);
        } catch (IOException error) {
            throw new UncheckedIOException("Cannot read the reserved Java names for offline login.", error);
        }
        Map<String, UUID> result = new HashMap<>();
        var ids = new HashSet<UUID>();
        for (String name : names.stringPropertyNames()) {
            UUID id = UUID.fromString(names.getProperty(name));
            if (!JAVA_NAME.matcher(name).matches() || !name.equals(name.toLowerCase(Locale.ROOT)) || id.version() != 4
                    || !ids.add(id)) throw new IllegalStateException("Invalid reserved Java profile.");
            result.put(name, id);
        }
        reservations = Map.copyOf(result);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    private static UUID offlineId(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private UUID profileId(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return reservations.getOrDefault(key, offlineId(key));
    }

    boolean matches(String name, UUID id) {
        return JAVA_NAME.matcher(name).matches() && profileId(name).equals(id);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onLogin(AsyncPlayerPreLoginEvent event) {
        String name = event.getName();
        // Floodgate supplies its own, prefixed names and authenticated XUIDs.
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED || !JAVA_NAME.matcher(name).matches()) return;
        if (!offlineId(name).equals(event.getUniqueId())) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Unexpected Java login identity."));
            return;
        }
        UUID id = profileId(name);
        var connection = event.getConnection();
        var selected = connecting.compute(id, (key, active) -> active == null || !active.isConnected() ? connection : active);
        if (selected != connection) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("That Java username is already connected."));
            return;
        }
        if (!id.equals(event.getUniqueId())) event.setPlayerProfile(plugin.getServer().createProfileExact(id, name));
    }

    @EventHandler
    public void onClose(PlayerConnectionCloseEvent event) {
        if (!JAVA_NAME.matcher(event.getPlayerName()).matches()) return;
        connecting.computeIfPresent(profileId(event.getPlayerName()), (id, active) -> active.isConnected() ? active : null);
    }
}
