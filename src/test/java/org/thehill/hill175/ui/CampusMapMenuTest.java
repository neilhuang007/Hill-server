package org.thehill.hill175.ui;

import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CampusMapMenuTest {
    @Test void forgedOwnerAndUnauthenticatedResponsesDoNotConsumeTheOwnersSession() {
        UUID owner = UUID.randomUUID();
        var session = session(owner, 100);
        assertFalse(session.claim(UUID.randomUUID(), session, 101, true));
        assertFalse(session.claim(owner, session, 101, false));
        assertTrue(session.claim(owner, session, 102, true));
        assertFalse(session.claim(owner, session, 103, true));
    }

    @Test void replacedAndClosedDialogsRejectTheirOldButtons() {
        UUID owner = UUID.randomUUID();
        var old = session(owner, 100);
        var current = session(owner, 101);
        assertFalse(old.claim(owner, current, 102, true));
        assertFalse(old.claim(owner, null, 102, true));
        assertTrue(current.claim(owner, current, 102, true));
    }

    @Test void callbackExpiresAtTheConfiguredLifetime() {
        UUID owner = UUID.randomUUID();
        long lifetime = CampusMapMenu.sessionLifetime.toNanos();
        var expired = session(owner, 100);
        assertFalse(expired.claim(owner, expired, 99, true));
        assertFalse(expired.claim(owner, expired, 100 + lifetime, true));
        var active = session(owner, 100);
        assertTrue(active.claim(owner, active, 99 + lifetime, true));
    }

    @Test void onlyAMapWaitingForItsPackMayBeReplacedWhenThePackFinishes() {
        UUID owner = UUID.randomUUID();
        var waiting = loading(owner, 100);
        assertTrue(waiting.isLoading());
        assertTrue(waiting.canResume(101));
        assertFalse(new CampusMapMenu.Session(owner, CampusMapMenu.View.main, 0, 100).canResume(101));
        assertFalse(new CampusMapMenu.Session(owner, CampusMapMenu.View.buildings, 1, 100).canResume(101),
                "A player who chose the building list is not interrupted when the pack arrives.");
        assertTrue(new CampusMapMenu.Session(owner, CampusMapMenu.View.main, 0, 100).isMap());
        assertFalse(waiting.isMap());
    }

    @Test void aWaitingMapStopsWaitingAfterItsSessionExpiresOrIsUsed() {
        UUID owner = UUID.randomUUID();
        var expired = loading(owner, 100);
        assertFalse(expired.canResume(100 + CampusMapMenu.sessionLifetime.toNanos()));
        var used = loading(owner, 100);
        assertTrue(used.claim(owner, used, 101, true));
        assertFalse(used.canResume(102));
    }

    @Test void queuedButtonResponseCannotBeReplacedByAPackResult() {
        UUID owner = UUID.randomUUID();
        var session = loading(owner, 100);
        session.markPending(UUID.randomUUID());
        assertTrue(session.canResume(101));
        session.markPending(owner);
        assertFalse(session.canResume(101));
        assertTrue(session.claim(owner, session, 102, true));
    }

    @Test void theLoadingNoticeGivesUpAfterAboutTwentySecondsAndSessionsOutlastIt() {
        assertEquals(Duration.ofSeconds(20), CampusMapMenu.packLoadTimeout);
        assertTrue(CampusMapMenu.packLoadTimeout.compareTo(CampusMapMenu.sessionLifetime) < 0);
    }

    @Test void onlyArrivingInAnotherWorldCancelsAWaitingMap() {
        World first = mock(World.class), second = mock(World.class);
        assertFalse(CampusMapMenu.changesWorld(new Location(first, 0, 64, 0), new Location(first, 50, 70, 50)));
        assertTrue(CampusMapMenu.changesWorld(new Location(first, 0, 64, 0), new Location(second, 0, 64, 0)));
        assertFalse(CampusMapMenu.changesWorld(new Location(first, 0, 64, 0), null));
    }

    private static CampusMapMenu.Session session(UUID owner, long openedNanos) {
        return new CampusMapMenu.Session(owner, CampusMapMenu.View.main, 0, openedNanos);
    }

    private static CampusMapMenu.Session loading(UUID owner, long openedNanos) {
        return new CampusMapMenu.Session(owner, CampusMapMenu.View.loading, 0, openedNanos);
    }
}
