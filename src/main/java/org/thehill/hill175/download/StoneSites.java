package org.thehill.hill175.download;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Coordinates are fixed to the surveyed template. Site numbers are indexes into the versioned catalogue. */
final class StoneSites {
    record Point(int x, int y, int z) {}
    record Site(int id, int cx, int cz, int sy, char face, int plane, String base, byte[] cells) {
        Point point(int slot) {
            int cell = cells[slot] & 255;
            int a = cell / 16, b = cell % 16;
            return switch (face) {
                case 'U' -> new Point(b, plane, a);
                case 'N', 'S' -> new Point(b, a, plane);
                case 'E', 'W' -> new Point(plane, a, b);
                default -> throw new IllegalStateException("Unknown stone face");
            };
        }
        Point outside(Point p, int distance) {
            return new Point(p.x + (face == 'E' ? distance : face == 'W' ? -distance : 0),
                    p.y + (face == 'U' ? distance : 0), p.z + (face == 'S' ? distance : face == 'N' ? -distance : 0));
        }
        Point world(int slot) {
            Point p = point(slot);
            return new Point(cx * 16 + p.x, sy * 16 + p.y, cz * 16 + p.z);
        }
        String accent() {
            return switch (base) {
                case "stone_bricks", "deepslate_tiles", "deepslate_bricks" -> "cracked_" + base;
                case "cobblestone" -> "mossy_cobblestone";
                case "tuff_bricks" -> "polished_tuff";
                case "granite" -> "polished_granite";
                case "polished_tuff_slab" -> "tuff_slab";
                case "smooth_stone_slab" -> "polished_andesite_slab";
                case "stone_slab" -> "andesite_slab";
                case "stone_brick_slab" -> "mossy_stone_brick_slab";
                case "stone" -> "andesite";
                case "andesite" -> "stone";
                case "smooth_stone" -> "polished_andesite";
                case "polished_andesite" -> "smooth_stone";
                default -> throw new IllegalStateException("Unknown stone material");
            };
        }
        // Quaternary, single parity check. One misplaced accent cannot become a different complete code.
        // Every site separates the first 1024 issues. Across three site classes all 30 serial bits are recoverable.
        String pattern(int serial) {
            int upper = switch (id % 3) {
                case 1 -> serial >>> 10;
                case 2 -> serial >>> 20;
                default -> 0;
            };
            int siteCode = (serial + (serial >>> 10) + (serial >>> 20) + upper + 379 * id) & 1023;
            StringBuilder digits = new StringBuilder(6);
            int sum = 0;
            for (int i = 0; i < 5; i++) {
                int digit = (siteCode >> (2 * i)) & 3;
                digits.append(digit);
                sum += digit;
            }
            return digits.append(sum & 3).toString();
        }
    }

    static final List<Site> ALL = load();
    static final Map<String, Map<Integer, List<Site>>> REGIONS = index();

    private static List<Site> load() {
        var input = StoneSites.class.getResourceAsStream("/campus-stone-sites.tsv");
        if (input == null) throw new IllegalStateException("Missing stone site catalogue");
        List<Site> sites = new ArrayList<>();
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.US_ASCII))) {
            for (String line; (line = reader.readLine()) != null;) {
                String[] f = line.split("\\t");
                sites.add(new Site(sites.size(), Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                        f[3].charAt(0), Integer.parseInt(f[4]), f[5], HexFormat.of().parseHex(f[6])));
            }
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
        return List.copyOf(sites);
    }

    private static Map<String, Map<Integer, List<Site>>> index() {
        Map<String, Map<Integer, List<Site>>> regions = new HashMap<>();
        for (Site s : ALL) {
            String region = "r." + (s.cx >> 5) + "." + (s.cz >> 5) + ".mca";
            int slot = (s.cx & 31) + 32 * (s.cz & 31);
            regions.computeIfAbsent(region, ignored -> new HashMap<>()).computeIfAbsent(slot, ignored -> new ArrayList<>()).add(s);
        }
        return regions;
    }
}
