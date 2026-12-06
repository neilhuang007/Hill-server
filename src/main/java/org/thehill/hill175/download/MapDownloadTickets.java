package org.thehill.hill175.download;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Download tickets. {@link #reserve} only touches memory, so it is safe on the game thread; the fsync'd
 * fingerprint record is written by {@link #persist} on a worker thread. {@link #lookup} is lock free and
 * never purges (expiry is checked inline, {@link #purge} runs on the housekeeping schedule), so HTTP
 * threads never queue behind a thread that holds the state lock or is waiting on the disk.
 */
final class MapDownloadTickets {
    static final Duration LIFETIME = Duration.ofMinutes(15);
    private static final Duration WINDOW = Duration.ofHours(1);
    private static final long MAX_AUDIT_BYTES = 64L * 1024 * 1024;
    private final SecureRandom random = new SecureRandom();
    private final Path audit;
    private final Object fileLock = new Object();
    private final Map<String, Ticket> active = new ConcurrentHashMap<>();
    private final Map<UUID, ArrayDeque<Instant>> issued = new HashMap<>();
    private final Map<UUID, Instant> retryAfter = new HashMap<>();

    MapDownloadTickets(Path audit) {
        this.audit = audit;
    }

    /** Applies the limits and registers a ticket in memory only. Call {@link #persist} before handing out the link. */
    synchronized Ticket reserve(UUID player, Instant now) {
        purge(now);
        if (retryAfter.containsKey(player)) throw new IllegalStateException("Could not finish the last copy. Please wait 30 seconds before trying again.");
        if (active.size() >= 64) throw new IllegalStateException("Too many active downloads. Try again later.");
        ArrayDeque<Instant> history = issued.computeIfAbsent(player, ignored -> new ArrayDeque<>());
        if (history.size() >= 3) throw new IllegalStateException("Download limit reached. Try again in an hour.");
        Ticket ticket = new Ticket(player, randomBase64(32), randomBase64(24), now.plus(LIFETIME));
        history.addLast(now);
        active.put(ticket.token(), ticket);
        return ticket;
    }

    /** Appends the fingerprint record and forces it to disk. Holds no lock that the game thread or HTTP threads use. */
    void persist(Ticket ticket) throws IOException {
        Instant issuedAt = ticket.expires().minus(LIFETIME);
        String line = issuedAt + "\t" + ticket.player() + "\t" + ticket.fingerprint() + System.lineSeparator();
        byte[] record = line.getBytes(StandardCharsets.UTF_8);
        synchronized (fileLock) {
            if (Files.isSymbolicLink(audit)) throw new IOException("Audit file cannot be a symlink.");
            try (FileChannel channel = FileChannel.open(audit, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)) {
                StudentMapDownloadService.privatePermissions(audit, false);
                if (channel.size() + record.length > MAX_AUDIT_BYTES) throw new IOException("Fingerprint audit file is full.");
                ByteBuffer buffer = ByteBuffer.wrap(record);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        }
    }

    /** Reserves and persists in one call. A ticket whose record could not be written is discarded without a cooldown. */
    Ticket issue(UUID player, Instant now) throws IOException {
        Ticket ticket = reserve(player, now);
        try {
            persist(ticket);
        } catch (IOException | RuntimeException failure) {
            cancel(ticket.token());
            throw failure;
        }
        return ticket;
    }

    /** Valid tickets only; an expired ticket is reported as missing even before the next purge removes it. */
    Ticket lookup(String token, Instant now) {
        Ticket ticket = active.get(token);
        return ticket != null && now.isBefore(ticket.expires()) ? ticket : null;
    }

    /** Withdraws a ticket that never produced a link, without penalising the player. */
    synchronized void cancel(String token) {
        Ticket withdrawn = active.remove(token);
        if (withdrawn == null) return;
        ArrayDeque<Instant> history = issued.get(withdrawn.player());
        if (history != null) history.remove(withdrawn.expires().minus(LIFETIME));
    }

    synchronized void revoke(String token) {
        Ticket failed = active.remove(token);
        if (failed == null) return;
        ArrayDeque<Instant> history = issued.get(failed.player());
        if (history != null) history.remove(failed.expires().minus(LIFETIME));
        retryAfter.put(failed.player(), Instant.now().plusSeconds(30));
    }

    synchronized void purge(Instant now) {
        active.values().removeIf(ticket -> !now.isBefore(ticket.expires()));
        retryAfter.values().removeIf(until -> !now.isBefore(until));
        Iterator<Map.Entry<UUID, ArrayDeque<Instant>>> iterator = issued.entrySet().iterator();
        while (iterator.hasNext()) {
            ArrayDeque<Instant> times = iterator.next().getValue();
            while (!times.isEmpty() && !times.peekFirst().plus(WINDOW).isAfter(now)) times.removeFirst();
            if (times.isEmpty()) iterator.remove();
        }
    }

    private String randomBase64(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    record Ticket(UUID player, String token, String fingerprint, Instant expires) { }
}
