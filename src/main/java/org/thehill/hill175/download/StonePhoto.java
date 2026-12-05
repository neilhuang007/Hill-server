package org.thehill.hill175.download;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/** Staff CLI. No player information or site catalogue is added to the download. */
public final class StonePhoto {
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("near")) {
            int x = Integer.parseInt(args[1]), z = Integer.parseInt(args[2]);
            StoneSites.ALL.stream().sorted(Comparator.comparingDouble(s -> {
                var p = s.world(12);
                return Math.hypot(p.x() - (double) x, p.z() - (double) z);
            })).limit(12).forEach(s -> System.out.printf("%d  %s  %s face %s%n", s.id(), s.world(12), s.base(), s.face()));
        } else if (args.length == 2 && args[0].equals("layout")) {
            var s = StoneSites.ALL.get(Integer.parseInt(args[1]));
            System.out.printf("Site %d, face %s. Look for %s among %s.%n", s.id(), s.face(), s.accent(), s.base());
            System.out.println("Grid as seen from outside. For floors, north is at the top.");
            String[][] grid = new String[16][16];
            for (int i = 0; i < 24; i++) {
                int v = s.cells()[i] & 255, row = v >> 4, col = v & 15;
                if (s.face() != 'U') row = 15 - row;
                if (s.face() == 'N' || s.face() == 'E') col = 15 - col;
                grid[row][col] = "" + (char)('A' + i / 4) + (i % 4);
            }
            for (String[] row : grid) {
                for (String cell : row) System.out.print(cell == null ? " . " : cell + " ");
                System.out.println();
            }
            for (int group = 0; group < 6; group++) {
                System.out.print((char) ('A' + group));
                for (int digit = 0; digit < 4; digit++) System.out.printf("  %d=%s", digit, s.world(group * 4 + digit));
                System.out.println();
            }
        } else if (args.length >= 3 && args[0].equals("match")) {
            Path state = Path.of(args[1]);
            Map<Integer, String> observations = new HashMap<>();
            for (int n = 2; n < args.length; n++) {
                String[] pair = args[n].split("=", 2);
                int site = Integer.parseInt(pair[0]);
                if (pair.length != 2 || site < 0 || site >= StoneSites.ALL.size() || !pair[1].matches("[0-3?]{6}")
                        || observations.put(site, pair[1]) != null) throw new IllegalArgumentException("Expected distinct site=ABCDEF readings");
            }
            match(state, observations);
        } else {
            throw new IllegalArgumentException("Use near X Z | layout SITE | match STATE_DIR SITE=ABCDEF [SITE=ABCDEF ...]");
        }
    }

    static boolean agrees(String pattern, String reading) {
        for (int i = 0; i < 6; i++) if (reading.charAt(i) != '?' && reading.charAt(i) != pattern.charAt(i)) return false;
        return true;
    }

    private static void match(Path state, Map<Integer, String> readings) throws Exception {
        Set<Integer> candidates = new TreeSet<>();
        Map<Integer, List<String>> copies = new HashMap<>();
        try (Stream<String> lines = Files.lines(state.resolve("stone-copies-v1.tsv"))) {
            for (Iterator<String> it = lines.iterator(); it.hasNext();) {
                String[] fields = it.next().split("\\t", -1);
                int serial = Integer.parseInt(fields[1]);
                BitSet sites = BitSet.valueOf(Base64.getDecoder().decode(fields[2]));
                if (readings.entrySet().stream().allMatch(r -> sites.get(r.getKey())
                        && agrees(StoneSites.ALL.get(r.getKey()).pattern(serial), r.getValue()))) {
                    candidates.add(serial);
                    copies.computeIfAbsent(serial, ignored -> new ArrayList<>()).add(fields[0]);
                }
            }
        }
        if (candidates.size() != 1 || readings.values().stream().noneMatch(s -> !s.contains("?"))) {
            System.out.printf("Inconclusive. %d issued copy patterns are compatible.%n", candidates.size());
            return;
        }
        int serial = candidates.iterator().next();
        try (Stream<String> lines = Files.lines(state.resolve("stone-issues-v1.tsv"))) {
            String player = lines.filter(s -> s.startsWith(serial + "\t")).findFirst().orElseThrow().split("\\t")[1];
            System.out.println("Compatible issued account: " + player);
            System.out.println("Copy IDs to verify in transfers.tsv: " + String.join(", ", copies.get(serial)));
        }
    }
}
