package org.thehill.hill175.download;

import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.BinaryTagTypes;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.kyori.adventure.nbt.ListBinaryTag;
import net.jpountz.lz4.LZ4BlockInputStream;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Rewrites only surveyed overworld chunks in a private scratch copy. All unrelated region records remain byte identical. */
final class StoneRegion {
    private static final int SECTOR = 4096;
    private static final int MAX_NBT = 8 << 20;

    static void mark(Path input, Path scratch, Map<Integer, List<StoneSites.Site>> sites,
                     int copyNumber, BitSet coverage) throws IOException {
        Files.copy(input, scratch, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (RandomAccessFile file = new RandomAccessFile(scratch.toFile(), "rw")) {
            long size = file.length();
            if (size < 2 * SECTOR || size % SECTOR != 0) return;
            int[] locations = new int[1024];
            BitSet used = new BitSet();
            used.set(0, 2);
            for (int i = 0; i < locations.length; i++) {
                int location = file.readInt();
                locations[i] = location;
                if (location == 0) continue;
                int offset = location >>> 8, count = location & 255;
                int occupied = used.nextSetBit(offset);
                if (offset < 2 || count == 0 || (long)(offset + count) * SECTOR > size
                        || (occupied >= 0 && occupied < offset + count)) return;
                used.set(offset, offset + count);
            }
            for (var entry : sites.entrySet()) {
                int slot = entry.getKey(), location = locations[slot];
                if (location == 0 || (location & 255) == 255) continue;
                int offset = location >>> 8, allocation = location & 255;
                file.seek((long) offset * SECTOR);
                int length = file.readInt(), compression = file.readUnsignedByte();
                if (length <= 1 || length > allocation * SECTOR - 4 || compression < 1 || compression > 4) continue;
                byte[] record = new byte[length - 1];
                file.readFully(record);
                CompoundBinaryTag root;
                try (InputStream inputBytes = stream(record, compression)) {
                    byte[] raw = inputBytes.readNBytes(MAX_NBT + 1);
                    if (raw.length > MAX_NBT || raw.length == 0 || raw[0] != 10) continue;
                    root = BinaryTagIO.reader(MAX_NBT).read(new ByteArrayInputStream(raw));
                }
                CompoundBinaryTag marked = edit(root, entry.getValue(), copyNumber, coverage);
                if (marked == root) continue;
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (var compressed = new DeflaterOutputStream(bytes)) { BinaryTagIO.writer().write(marked, compressed); }
                int count = (bytes.size() + 5 + SECTOR - 1) / SECTOR;
                if (count >= 255) throw new IOException("Marked chunk exceeds inline Anvil limit");
                int target = offset;
                if (count > allocation) {
                    target = Math.toIntExact(file.length() / SECTOR);
                    file.seek((long) offset * SECTOR);
                    file.write(new byte[allocation * SECTOR]);
                }
                file.seek((long) target * SECTOR);
                file.writeInt(bytes.size() + 1);
                file.writeByte(2);
                file.write(bytes.toByteArray());
                int clear = (target == offset ? allocation : count) * SECTOR - bytes.size() - 5;
                file.write(new byte[clear]);
                file.seek(slot * 4L);
                file.writeInt(target << 8 | count);
            }
        }
    }

    private static InputStream stream(byte[] value, int type) throws IOException {
        var in = new ByteArrayInputStream(value);
        return switch (type) {
            case 1 -> new GZIPInputStream(in);
            case 2 -> new InflaterInputStream(in);
            case 3 -> in;
            case 4 -> new LZ4BlockInputStream(in);
            default -> throw new IOException("Unsupported chunk compression");
        };
    }

    private static CompoundBinaryTag edit(CompoundBinaryTag root, List<StoneSites.Site> sites, int serial, BitSet coverage) {
        ListBinaryTag sections = root.getList("sections", BinaryTagTypes.COMPOUND);
        ListBinaryTag result = sections;
        Set<StoneSites.Point> reserved = new HashSet<>();
        for (var site : sites) {
            if (site.cx() != root.getInt("xPos", Integer.MIN_VALUE) || site.cz() != root.getInt("zPos", Integer.MIN_VALUE)) continue;
            for (int k = 0; k < result.size(); k++) {
                var section = result.getCompound(k);
                if (section.getByte("Y") != site.sy()) continue;
                var updated = editSection(section.getCompound("block_states"), site, serial, reserved);
                if (updated != null) {
                    result = result.set(k, section.put("block_states", updated), null);
                    coverage.set(site.id());
                    for (int i = 0; i < 24; i++) reserved.add(site.world(i));
                }
                break;
            }
        }
        return result == sections ? root : root.put("sections", result);
    }

    private static CompoundBinaryTag editSection(CompoundBinaryTag states, StoneSites.Site site, int serial,
                                                  Set<StoneSites.Point> reserved) {
        var palette = states.getList("palette", BinaryTagTypes.COMPOUND);
        if (palette.isEmpty() || palette.size() > 4096) return null;
        int bits = bits(palette.size()), per = 64 / bits;
        long[] words = states.getLongArray("data");
        if (palette.size() == 1 || words.length != (4096 + per - 1) / per) return null;
        String base = "minecraft:" + site.base(), accent = "minecraft:" + site.accent();
        CompoundBinaryTag variant = CompoundBinaryTag.empty().putString("Name", accent);
        CompoundBinaryTag expected = CompoundBinaryTag.empty().putString("Name", base);
        if (base.endsWith("_slab")) {
            var props = CompoundBinaryTag.empty().putString("type", "bottom").putString("waterlogged", "false");
            expected = expected.put("Properties", props);
            variant = variant.put("Properties", props);
        }
        int accentIndex = -1;
        String[] names = new String[palette.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = palette.getCompound(i).getString("Name");
            if (palette.getCompound(i).equals(variant)) accentIndex = i;
        }
        int[] values = new int[4096];
        for (int i = 0; i < values.length; i++) {
            values[i] = (int) (words[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
            if (values[i] >= names.length) return null;
        }
        for (int i = 0; i < 24; i++) {
            var p = site.point(i);
            if (reserved.contains(site.world(i)) || !expected.equals(palette.getCompound(values[index(p)]))) return null;
            for (int distance = 1; distance <= 2; distance++) {
                String name = names[values[index(site.outside(p, distance))]];
                if (!name.equals("minecraft:air") && !name.equals("minecraft:cave_air")) return null;
            }
        }
        if (accentIndex < 0) {
            accentIndex = palette.size();
            palette = palette.add(variant);
        }
        String digits = site.pattern(serial);
        for (int group = 0; group < 6; group++) values[index(site.point(group * 4 + digits.charAt(group) - '0'))] = accentIndex;
        int newBits = bits(palette.size()), newPer = 64 / newBits;
        long[] packed = new long[(4096 + newPer - 1) / newPer];
        for (int i = 0; i < values.length; i++) packed[i / newPer] |= (long) values[i] << (i % newPer * newBits);
        return states.put("palette", palette).putLongArray("data", packed);
    }

    private static int index(StoneSites.Point p) { return p.y() * 256 + p.z() * 16 + p.x(); }
    private static int bits(int size) { return Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1)); }
}
