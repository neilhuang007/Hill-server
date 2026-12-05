package org.thehill.hill175.download;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class AnvilCopyFingerprint {
    private static final int SECTOR = 4096;
    private static final int HEADER = 2 * SECTOR;
    private static final Set<String> REGION_DIRS = Set.of("region", "entities", "poi");
    private static final Pattern REGION_NAME = Pattern.compile("r\\.-?\\d+\\.-?\\d+\\.mca");
    private static final Pattern FINGERPRINT = Pattern.compile("[A-Za-z0-9_-]{32}");
    private static final String MAGIC = "HILL175-COPY-V1:";
    private static final int MARKER_BYTES = MAGIC.length() + 32;

    private final List<Slot> slots;
    private final byte[] marker;
    private int next;

    private AnvilCopyFingerprint(List<Slot> slots, String fingerprint) {
        this.slots = slots;
        this.marker = (MAGIC + fingerprint).getBytes(StandardCharsets.US_ASCII);
    }

    static boolean isCandidate(Path relative) {
        return relative.getNameCount() >= 2 && !relative.getName(0).toString().equals("datapacks")
                && REGION_DIRS.contains(relative.getParent().getFileName().toString())
                && REGION_NAME.matcher(relative.getFileName().toString()).matches();
    }

    static boolean isFingerprint(String fingerprint) {
        return FINGERPRINT.matcher(fingerprint).matches();
    }

    static AnvilCopyFingerprint prepare(FileChannel file, long size, String fingerprint) throws IOException {
        return new AnvilCopyFingerprint(scan(file, size), fingerprint);
    }

    void apply(long position, byte[] buffer, int count) {
        long end = position + count;
        while (next < slots.size()) {
            long start = slots.get(next).position();
            if (start >= end) return;
            long copyStart = Math.max(position, start);
            long copyEnd = Math.min(end, start + marker.length);
            if (copyEnd > copyStart) {
                System.arraycopy(marker, (int) (copyStart - start), buffer, (int) (copyStart - position),
                        (int) (copyEnd - copyStart));
            }
            if (end < start + marker.length) return;
            next++;
        }
    }

    private static List<Slot> scan(FileChannel file, long size) throws IOException {
        if (size < HEADER || size % SECTOR != 0) return List.of();
        ByteBuffer locations = ByteBuffer.allocate(SECTOR);
        if (!read(file, locations, 0)) return List.of();
        List<Allocation> allocations = new ArrayList<>();
        while (locations.hasRemaining()) {
            int location = locations.getInt();
            if (location == 0) continue;
            long start = (long) (location >>> 8) * SECTOR;
            int sectors = location & 0xff;
            long end = start + (long) sectors * SECTOR;
            if (start < HEADER || sectors == 0 || sectors == 255 || end > size) return List.of();
            allocations.add(new Allocation(start, end));
        }
        allocations.sort(Comparator.comparingLong(Allocation::start));
        long previousEnd = HEADER;
        for (Allocation allocation : allocations) {
            if (allocation.start() < previousEnd) return List.of();
            previousEnd = allocation.end();
        }

        ByteBuffer chunk = ByteBuffer.allocate(5);
        ByteBuffer rawMarker = ByteBuffer.allocate(MARKER_BYTES);
        List<Slot> slots = new ArrayList<>();
        for (Allocation allocation : allocations) {
            if (!read(file, chunk, allocation.start())) return List.of();
            int length = chunk.getInt();
            int version = chunk.get() & 0xff;
            int compression = version & 0x7f;
            if (compression < 1 || compression > 4) return List.of();
            long recordBytes = (long) Integer.BYTES + length;
            long allocatedBytes = allocation.end() - allocation.start();
            if (length < 1 || recordBytes > allocatedBytes
                    || recordBytes <= allocatedBytes - SECTOR) return List.of();
            if ((version & 0x80) != 0) {
                if (length != 1 || allocatedBytes != SECTOR) return List.of();
                continue;
            }
            if (length == 1) return List.of();
            if (allocatedBytes - recordBytes < MARKER_BYTES) continue;
            long position = allocation.end() - MARKER_BYTES;
            if (!read(file, rawMarker, position)) return List.of();
            byte[] bytes = rawMarker.array();
            String marker = new String(bytes, StandardCharsets.US_ASCII);
            if (marker.startsWith(MAGIC) && isFingerprint(marker.substring(MAGIC.length()))) {
                slots.add(new Slot(position, marker.substring(MAGIC.length())));
            } else if (isZero(bytes)) {
                slots.add(new Slot(position, null));
            }
        }
        return slots;
    }

    private static boolean isZero(byte[] bytes) {
        for (byte b : bytes) if (b != 0) return false;
        return true;
    }

    private static boolean read(FileChannel file, ByteBuffer buffer, long position) throws IOException {
        buffer.clear();
        while (buffer.hasRemaining()) {
            if (file.read(buffer, position + buffer.position()) <= 0) return false;
        }
        buffer.flip();
        return true;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("Usage: AnvilCopyFingerprint <extracted-region.mca>");
            System.exit(2);
        }
        Path region = Path.of(args[0]);
        if (!Files.isRegularFile(region, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a regular Anvil file.");
        Map<String, Integer> counts = new TreeMap<>();
        try (FileChannel file = FileChannel.open(region, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            for (Slot slot : scan(file, file.size())) {
                if (slot.fingerprint() != null) counts.merge(slot.fingerprint(), 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            System.err.println("No Hill: Minecraft Edition copy fingerprint found in supported Anvil padding.");
            System.exit(1);
        }
        if (counts.size() > 1) System.err.println("Mixed copy fingerprints; do not attribute this region to a single copy.");
        counts.forEach((fingerprint, count) -> System.out.println(fingerprint + "\t" + count));
    }

    private record Allocation(long start, long end) { }
    private record Slot(long position, String fingerprint) { }
}
