package org.thehill.hill175.auth;

import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.function.BooleanSupplier;

/**
 * Decides when the sign-in popup opens for one connection, on the server thread only.
 * The popup opens once automatically after the client reports that it finished loading
 * (Bedrock clients get a little longer, because they drop forms while still loading).
 * A fallback timer covers a client that never reports. Later reopenings are always explicit.
 */
public final class SignInPopupTimer {
    public static final long FALLBACK_TICKS = 100L;
    public static final long JAVA_OPEN_TICKS = 1L;
    public static final long BEDROCK_OPEN_TICKS = 21L;

    private final JavaPlugin plugin;
    private final boolean bedrock;
    private final BooleanSupplier stillWanted;
    private final Runnable open;
    private boolean loaded;
    private boolean shown;
    private boolean cancelled;
    private BukkitTask pending;

    /**
     * @param stillWanted checked right before every opening; false means the player no longer needs a popup
     * @param open shows the popup for whatever sign-in step the player is on
     */
    public SignInPopupTimer(JavaPlugin plugin, boolean bedrock, BooleanSupplier stillWanted, Runnable open) {
        this.plugin = plugin;
        this.bedrock = bedrock;
        this.stillWanted = stillWanted;
        this.open = open;
    }

    /** Arms the fallback for a client that never reports that it has loaded. */
    public void start() {
        schedule(FALLBACK_TICKS, true);
    }

    /** The client finished loading (or Paper timed it out). Ignored once the popup has been shown. */
    public void clientLoaded() {
        if (cancelled || loaded || shown) return;
        loaded = true;
        schedule(bedrock ? BEDROCK_OPEN_TICKS : JAVA_OPEN_TICKS, true);
    }

    /** Opens the popup again after a short delay, for example after a failed code or an empty submit. */
    public void reopen(long delayTicks) {
        if (cancelled) return;
        schedule(Math.max(0L, delayTicks), false);
    }

    public boolean shownAutomatically() {
        return shown;
    }

    /** Nothing opens afterwards. Used when the player signs in, leaves or enters as an administrator. */
    public void cancel() {
        cancelled = true;
        clearPending();
    }

    private void schedule(long delayTicks, boolean automatic) {
        clearPending();
        pending = plugin.getServer().getScheduler().runTaskLater(plugin, () -> fire(automatic), delayTicks);
    }

    private void fire(boolean automatic) {
        pending = null;
        if (cancelled || (automatic && shown) || !stillWanted.getAsBoolean()) return;
        shown = true;
        open.run();
    }

    private void clearPending() {
        BukkitTask task = pending;
        pending = null;
        if (task != null) task.cancel();
    }
}
