package org.thehill.hill175.listener;

import net.kyori.adventure.text.TextReplacementConfig;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.regex.Pattern;

/** Advertise the current project name while preserving the operator's saved MOTD. */
public final class ServerListBrand {
    static final String NAME = "Hill: Minecraft Edition";
    static final Pattern PREVIOUS_NAME = Pattern.compile(
            "(?i)\\b(?:Hill(?: School)?\\s*175(?:th Anniversary)?|175th Anniversary)\\b");
    static final TextReplacementConfig JAVA_MOTD = TextReplacementConfig.builder()
            .match(PREVIOUS_NAME).replacement(NAME).build();

    private ServerListBrand() {}

    /** Use the optional Geyser public API even when Java MOTD passthrough is disabled. */
    public static Runnable subscribeBedrock(Plugin owner) {
        Plugin geyser = owner.getServer().getPluginManager().getPlugin("Geyser-Spigot");
        if (geyser == null || !geyser.isEnabled()) return null;
        try {
            ClassLoader loader = geyser.getClass().getClassLoader();
            Class<?> api = loader.loadClass("org.geysermc.geyser.api.GeyserApi");
            Method eventBus = api.getMethod("eventBus");
            Object bus = eventBus.invoke(api.getMethod("api").invoke(null));
            Object registrar = loader.loadClass("org.geysermc.geyser.api.event.EventRegistrar")
                    .getMethod("of", Object.class).invoke(null, owner);
            Class<?> ping = loader.loadClass("org.geysermc.geyser.api.event.connection.GeyserBedrockPingEvent");
            Method read = ping.getMethod("primaryMotd");
            Method write = ping.getMethod("primaryMotd", String.class);
            Consumer<Object> update = event -> {
                try {
                    String original = (String) read.invoke(event);
                    String advertised = PREVIOUS_NAME.matcher(original).replaceAll(NAME);
                    if (!advertised.equals(original)) write.invoke(event, advertised);
                } catch (ReflectiveOperationException exception) {
                    throw new IllegalStateException("Cannot set the Bedrock server list name.", exception);
                }
            };
            Class<?> busType = eventBus.getReturnType();
            Method remove = busType.getMethod("unregisterAll", Object.class);
            busType.getMethod("subscribe", Object.class, Class.class, Consumer.class)
                    .invoke(bus, registrar, ping, update);
            return () -> {
                try {
                    remove.invoke(bus, registrar);
                } catch (ReflectiveOperationException exception) {
                    owner.getLogger().log(Level.WARNING, "Could not remove the Bedrock server list listener.", exception);
                }
            };
        } catch (ReflectiveOperationException | LinkageError exception) {
            owner.getLogger().log(Level.WARNING, "Could not update the Bedrock server list name.", exception);
            return null;
        }
    }
}
