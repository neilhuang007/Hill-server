package org.thehill.hill175.minigames.leaderboard;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class HubLeaderboardsTest {
    @Test
    void keepsOneBestRacePerDriverAndAnIndependentFastestLapAcrossRestarts(@TempDir Path folder) {
        Path file = folder.resolve("records.tsv");
        Logger logger = Logger.getAnonymousLogger();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), lapOnly = UUID.randomUUID();
        try (var records = new GrandPrixRecords(file, "circuit", logger)) {
            records.recordFinish(second, "Blue", 2600, 800);
            records.recordFinish(first, "Red", 2400, 760);
            records.recordFinish(first, "Red", 2500, 740);
            records.recordLap(lapOnly, "Green", 710);
            assertEquals(1, records.topRaces(1).size());
        }
        try (var records = new GrandPrixRecords(file, "circuit", logger)) {
            assertEquals(List.of(new GrandPrixRecords.Entry(first, "Red", 2400, 740),
                    new GrandPrixRecords.Entry(second, "Blue", 2600, 800)), records.topRaces(10));
            assertEquals(lapOnly, records.fastestLap().orElseThrow().player());
        }
        try (var records = new GrandPrixRecords(file, "different circuit", logger)) {
            assertTrue(records.topRaces(10).isEmpty());
            assertTrue(records.fastestLap().isEmpty());
        }
    }

    @Test
    void bothBoardsShowRanksAndTimesInPlainTextEvenWithoutDisplayFormatting() {
        var plain = PlainTextComponentSerializer.plainText();
        String parkour = plain.serialize(LeaderboardText.parkour(List.of(
                new LeaderboardText.Row("Runner", LeaderboardText.formatMillis(78269)))));
        assertTrue(parkour.contains("HILL ROOFTOP RUN"));
        assertTrue(parkour.contains("#1 Runner  1:18.26"));
        String race = plain.serialize(LeaderboardText.grandPrix(
                List.of(new LeaderboardText.Row("Driver", LeaderboardText.formatTicks(2400))),
                new LeaderboardText.Row("Rival", LeaderboardText.formatTicks(610))));
        assertTrue(race.contains("HILL GRAND PRIX"));
        assertTrue(race.contains("#1 Driver  2:00.00"));
        assertTrue(race.contains("Fastest lap: Rival 0:30.50"));
        assertTrue(plain.serialize(LeaderboardText.parkour(List.of())).contains("No times yet"));
        assertTrue(plain.serialize(LeaderboardText.grandPrix(List.of(), null)).contains("No times yet"));
    }
}
