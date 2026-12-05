package org.thehill.hill175.download;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Never recycle copy numbers. Copy coverage is recorded only after the ZIP is closed successfully. */
final class StoneLedger {
    private final Path directory;
    private Map<String, Integer> issued;
    StoneLedger(Path directory) { this.directory = directory; }

    synchronized int reserve(UUID player, String fingerprint) throws IOException {
        Path path = directory.resolve("stone-issues-v1.tsv");
        if (issued == null) {
            Map<String, Integer> loaded = new HashMap<>();
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS) && Files.exists(directory.resolve("stone-copies-v1.tsv"))) {
                throw new IOException("Restore the missing stone issue registry before issuing another copy");
            }
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid stone registry");
                for (String line : Files.readAllLines(path, StandardCharsets.US_ASCII)) {
                    String[] fields = line.split("\\t");
                    if (fields.length != 3 || Integer.parseInt(fields[0]) != loaded.size()
                            || !AnvilCopyFingerprint.isFingerprint(fields[2])
                            || loaded.put(fields[2], loaded.size()) != null) throw new IOException("Invalid stone registry");
                }
            }
            issued = loaded;
        }
        Integer previous = issued.get(fingerprint);
        if (previous != null) return previous;
        int id = issued.size();
        append(path, id + "\t" + player + "\t" + fingerprint);
        issued.put(fingerprint, id);
        return id;
    }

    synchronized void coverage(String fingerprint, int copyNumber, BitSet sites) throws IOException {
        append(directory.resolve("stone-copies-v1.tsv"), fingerprint + "\t" + copyNumber + "\t"
                + Base64.getEncoder().encodeToString(sites.toByteArray()));
    }

    private static void append(Path path, String line) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            StudentMapDownloadService.privatePermissions(path, false);
            ByteBuffer bytes = StandardCharsets.US_ASCII.encode(line + "\n");
            if (channel.size() + bytes.remaining() > 64L * 1024 * 1024) throw new IOException("Stone registry is full");
            long start = channel.size();
            try {
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            } catch (IOException error) {
                try { channel.truncate(start); channel.force(true); }
                catch (IOException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
        }
    }
}
