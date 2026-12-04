package org.thehill.hill175.replay;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.access.AccessControl;
import org.thehill.hill175.competition.CompetitionModule;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.logging.Logger;

import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncidentStoreTest {
    @TempDir Path directory;
    private static final UUID ACTOR = UUID.fromString("64c2e6fa-31d5-4819-97ef-e525139dd247");
    private static final UUID WORLD = UUID.fromString("1ac8893e-e808-4ac3-ac6e-c0c952f05bba");

    @Test void roundTripsSafeTextAndFiltersExactActor() {
        IncidentRecord record = new IncidentRecord(Instant.parse("2026-10-20T10:00:00Z").toEpochMilli(), ACTOR,
                "Student.Name", IncidentRecord.Kind.PLACE, WORLD, "Hill Campus", -10, 64, 24, "sign=Hi, world", false);
        assertEquals(record, IncidentRecord.parse(record.serialize()));
        assertTrue(IncidentRecord.transport("student.name").test(record));
        assertTrue(IncidentRecord.transport(ACTOR.toString()).test(record));
        assertFalse(IncidentRecord.transport("Student").test(record));
        assertThrows(IllegalArgumentException.class, () -> IncidentRecord.parse("1\tgarbage"));
        assertThrows(IllegalArgumentException.class, () -> IncidentRecord.parse("x".repeat(2049)));
    }

    @Test void schoolRecordsUseVerifiedSubjectNotSharedNameTransportOrPreauth() throws Exception {
        var plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        var competition = mock(CompetitionModule.class);
        var access = mock(AccessControl.class);
        when(competition.usesMicrosoftAuthentication()).thenReturn(true);
        String owner = "entra:" + WORLD + ":" + ACTOR;
        String other = "entra:" + WORLD + ":" + WORLD;
        UUID profile = ReplayIdentity.profileId(owner);
        String name = "\uD840\uDC00".repeat(100); // 200 UTF-16 units; 100 valid name code points
        when(competition.displayName(owner)).thenReturn(name);
        when(competition.displayName(other)).thenReturn(name);
        World world = mock(World.class);
        when(world.getUID()).thenReturn(WORLD);
        when(world.getName()).thenReturn("campus");
        var service = new IncidentReplayService(plugin, competition, access);
        for (int i = 0; i < 4; i++) {
            var actor = mock(Player.class);
            when(actor.getLocation()).thenReturn(new Location(world, i, 64, 0));
            when(actor.getUniqueId()).thenReturn(UUID.randomUUID());
            when(actor.getName()).thenReturn("alias" + i);
            when(competition.isAuthenticated(actor)).thenReturn(i != 3);
            when(competition.participantKey(actor)).thenReturn(i < 2 ? owner : other);
            when(access.replaySubject("alias" + i)).thenReturn(i < 2 ? owner : other);
            var death = mock(PlayerDeathEvent.class);
            when(death.getEntity()).thenReturn(actor);
            service.onPlayerDeath(death);
        }
        var staff = mock(Player.class);
        when(staff.hasPermission("hill175.replay")).thenReturn(true);
        String[] args = {"recent", "15", "al"};
        assertTrue(service.onTabComplete(staff, null, "hillreplay", args).isEmpty());
        verify(access, never()).replayTargets(anyString());
        when(access.mayReviewReplays(staff)).thenReturn(true);
        when(access.replayTargets("al")).thenReturn(java.util.List.of("alias0", "alias1"));
        assertEquals(java.util.List.of("alias0", "alias1"), service.onTabComplete(staff, null, "hillreplay", args));
        service.close();
        try (var logs = new IncidentStore(directory.resolve("incident-replay"), Logger.getAnonymousLogger())) {
            assertEquals(3, logs.query(0, r -> true, 10).records().size());
            var rows = logs.query(0, service.filter("alias1"), 10).records();
            assertEquals(2, rows.size());
            assertTrue(rows.stream().allMatch(r -> r.schoolProfile() && r.name().equals(name) && r.actor().equals(profile)));
            assertEquals(rows, logs.query(0, service.filter("alias0"), 10).records());
            assertEquals(rows, logs.query(0, service.filter("profile:" + profile), 10).records());
            assertTrue(logs.query(0, service.filter("transport:alias0"), 10).records().isEmpty());
            IncidentRecord legacy = new IncidentRecord(1, profile, "alias1", IncidentRecord.Kind.DEATH, WORLD, "campus", 0, 64, 0, "player", false);
            assertFalse(service.filter("alias1").test(legacy)); // even an accidental raw UUID match is not attribution
            assertTrue(service.filter("transport:alias1").test(legacy));
        }
        assertFalse(ReplayIdentity.validLabel(name + "x"));
        assertFalse(ReplayIdentity.validLabel("bad\u202Elabel"));
        assertFalse(ReplayIdentity.validLabel("broken\uD800"));
    }

    @Test void keepsNewestMatchingRecordsAcrossSegments() throws Exception {
        long now = System.currentTimeMillis();
        IncidentRecord old = new IncidentRecord(now - 30_000, ACTOR, "Student", IncidentRecord.Kind.BREAK,
                WORLD, "campus", 1, 2, 3, "STONE", false);
        IncidentRecord mid = new IncidentRecord(now - 20_000, ACTOR, "Student", IncidentRecord.Kind.PLACE,
                WORLD, "campus", 4, 5, 6, "DIRT", false);
        IncidentRecord latest = new IncidentRecord(now - 10_000, ACTOR, "Student", IncidentRecord.Kind.POSITION,
                WORLD, "campus", 7, 8, 9, "sample", false);
        String day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();
        Files.writeString(directory.resolve("incident-" + day + "-00000.log"), old.serialize() + "\n" + mid.serialize() + "\n",
                StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("incident-" + day + "-00001.log"), "malformed\n" + latest.serialize() + "\n",
                StandardCharsets.UTF_8);
        try (IncidentStore store = new IncidentStore(directory, Logger.getAnonymousLogger())) {
            IncidentStore.Result result = store.query(now - 60_000, IncidentRecord.transport(ACTOR.toString()), 2);
            assertEquals(java.util.List.of(mid, latest), result.records());
            assertFalse(result.partial());
            assertEquals(java.util.List.of(), store.query(now - 60_000, IncidentRecord.transport("someone-else"), 2).records());
        }
    }
}
