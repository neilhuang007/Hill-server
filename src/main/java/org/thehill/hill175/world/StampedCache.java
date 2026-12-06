package org.thehill.hill175.world;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Keeps one loaded value per folder and reloads it only when the folder's files change. Checking
 * for a change costs a few file stats and happens at most once per interval, so frequent callers
 * (menus, teleports, sign-in) never re-validate or re-parse the template.
 */
final class StampedCache<T> {
    private static final long DEFAULT_RECHECK_NANOS = 5_000_000_000L;

    private record Held<T>(String stamp, long checkedAtNanos, T value) {
    }

    private final Function<Path, T> loader;
    private final String[] watched;
    private final LongSupplier nanoClock;
    private final long recheckNanos;
    private final Map<Path, Held<T>> held = new HashMap<>();

    StampedCache(Function<Path, T> loader, String... watched) {
        this(loader, System::nanoTime, DEFAULT_RECHECK_NANOS, watched);
    }

    StampedCache(Function<Path, T> loader, LongSupplier nanoClock, long recheckNanos, String... watched) {
        this.loader = loader;
        this.nanoClock = nanoClock;
        this.recheckNanos = recheckNanos;
        this.watched = watched;
    }

    /** The folder's value, loaded now only when nothing is held or the watched files changed. */
    synchronized T get(Path folder) {
        long now = nanoClock.getAsLong();
        Held<T> current = held.get(folder);
        if (current != null && now - current.checkedAtNanos() < recheckNanos) {
            return current.value();
        }
        String stamp = stampOf(folder);
        if (current != null && current.stamp().equals(stamp)) {
            held.put(folder, new Held<>(stamp, now, current.value()));
            return current.value();
        }
        T value = loader.apply(folder);
        held.put(folder, new Held<>(stamp, nanoClock.getAsLong(), value));
        return value;
    }

    synchronized void invalidate(Path folder) {
        held.remove(folder);
    }

    synchronized void invalidateAll() {
        held.clear();
    }

    private String stampOf(Path folder) {
        StringBuilder stamp = new StringBuilder(stampOfPath(folder));
        for (String name : watched) {
            stamp.append('|').append(name).append('=').append(stampOfPath(folder.resolve(name)));
        }
        return stamp.toString();
    }

    private static String stampOfPath(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            return attributes.lastModifiedTime().toMillis() + ":" + attributes.size();
        } catch (NoSuchFileException exception) {
            return "-";
        } catch (java.io.IOException exception) {
            return "?" + exception.getClass().getSimpleName();
        }
    }
}
