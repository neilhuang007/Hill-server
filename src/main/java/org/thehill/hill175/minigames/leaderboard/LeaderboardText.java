package org.thehill.hill175.minigames.leaderboard;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The text of the hub leaderboards. Everything a player reads sits in the text itself (colours, blank lines and all),
 * because Geyser shows a text display to Bedrock players as a plain name tag and ignores its background and width.
 */
final class LeaderboardText {
    static final String UNKNOWN_NAME = "Unknown";
    private static final int MAX_NAME_LENGTH = 24;
    private static final TextColor SILVER = TextColor.color(0xC0C0C0);
    private static final TextColor BRONZE = TextColor.color(0xCD7F32);
    private static final String FOOTER = "Play from the Minigames guide";

    /** One ranked line: the player's name and the time already formatted for reading. */
    record Row(String name, String time) { }

    private LeaderboardText() { }

    static Component parkour(List<Row> rows) {
        return board("HILL ROOFTOP RUN", NamedTextColor.GOLD, "Parkour · Best Times", rows, null);
    }

    static Component grandPrix(List<Row> rows, Row fastestLap) {
        return board("HILL GRAND PRIX", NamedTextColor.RED, "Fastest 3-Lap Races", rows, fastestLap);
    }

    private static Component board(String title, NamedTextColor titleColor, String subtitle, List<Row> rows, Row fastestLap) {
        List<Component> lines = new ArrayList<>();
        lines.add(Component.text(title, titleColor, TextDecoration.BOLD));
        lines.add(Component.text(subtitle, NamedTextColor.GRAY));
        lines.add(Component.empty());
        if (rows.isEmpty()) lines.add(Component.text("No times yet. Be the first!", NamedTextColor.GRAY, TextDecoration.ITALIC));
        for (int index = 0; index < rows.size(); index++) lines.add(row(index + 1, rows.get(index)));
        lines.add(Component.empty());
        if (fastestLap != null) lines.add(Component.text("Fastest lap: " + fastestLap.name() + " " + fastestLap.time(), NamedTextColor.LIGHT_PURPLE));
        lines.add(Component.text(FOOTER, NamedTextColor.DARK_GRAY));
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    private static Component row(int rank, Row row) {
        return Component.text()
                .append(Component.text("#" + rank, rankColor(rank)))
                .append(Component.text(" "))
                .append(Component.text(row.name(), NamedTextColor.WHITE))
                .append(Component.text("  "))
                .append(Component.text(row.time(), NamedTextColor.AQUA))
                .build();
    }

    private static TextColor rankColor(int rank) {
        return switch (rank) {
            case 1 -> NamedTextColor.GOLD;
            case 2 -> SILVER;
            case 3 -> BRONZE;
            default -> NamedTextColor.YELLOW;
        };
    }

    /** A name that is safe to show and to store on one tab-separated line; never null or empty. */
    static String displayName(String name) {
        if (name == null) return UNKNOWN_NAME;
        String cleaned = name.chars().filter(character -> !Character.isISOControl(character))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
        if (cleaned.length() > MAX_NAME_LENGTH) cleaned = cleaned.substring(0, MAX_NAME_LENGTH).strip();
        return cleaned.isEmpty() ? UNKNOWN_NAME : cleaned;
    }

    /** Parkour records its times in milliseconds. */
    static String formatMillis(long millis) {
        return formatCentiseconds(Math.max(0L, millis) / 10L);
    }

    /** Server ticks are 50 ms each, which is five centiseconds. */
    static String formatTicks(double ticks) {
        return formatCentiseconds((long) Math.floor(Math.max(0.0, ticks) * 5.0 + 1e-9));
    }

    private static String formatCentiseconds(long total) {
        return String.format(Locale.ROOT, "%d:%02d.%02d", total / 6000L, total / 100L % 60L, total % 100L);
    }
}
