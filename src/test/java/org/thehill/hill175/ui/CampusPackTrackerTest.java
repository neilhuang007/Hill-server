package org.thehill.hill175.ui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.bukkit.event.player.PlayerResourcePackStatusEvent.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.thehill.hill175.ui.CampusPackTracker.Change;
import static org.thehill.hill175.ui.CampusPackTracker.Phase;
import static org.thehill.hill175.ui.CampusPackTracker.Step;

class CampusPackTrackerTest {
    private static final long minute = CampusPackTracker.retryInterval.toNanos();
    private final CampusPackTracker tracker = new CampusPackTracker();
    private final UUID player = UUID.randomUUID();

    @Test void firstOpenOffersThePackAndLaterOpensKeepWaiting() {
        assertEquals(Step.offerAndWait, tracker.request(player, 0));
        assertEquals(Phase.loading, tracker.phase(player));
        assertEquals(Step.keepWaiting, tracker.request(player, 5_000_000_000L));
        assertEquals(Step.keepWaiting, tracker.request(player, minute - 1));
    }

    @Test void aLoadedPackOpensTheMapDirectlyFromThenOn() {
        tracker.request(player, 0);
        assertEquals(Change.none, tracker.status(player, ACCEPTED));
        assertEquals(Change.none, tracker.status(player, DOWNLOADED));
        assertEquals(Change.loaded, tracker.status(player, SUCCESSFULLY_LOADED));
        assertEquals(Step.showMap, tracker.request(player, 1));
        assertEquals(Step.showMap, tracker.request(player, 10 * minute));
        assertTrue(tracker.canShowMap(player));
    }

    @Test void aDeclinedPackIsNeverOfferedAgainOnThisConnection() {
        tracker.request(player, 0);
        assertEquals(Change.declined, tracker.status(player, DECLINED));
        assertEquals(Step.showList, tracker.request(player, 1));
        assertEquals(Step.showList, tracker.request(player, 1000 * minute));
        assertFalse(tracker.canShowMap(player));
    }

    @Test void everyFailureStatusMarksTheDownloadFailed() {
        for (var status : List.of(FAILED_DOWNLOAD, INVALID_URL, DISCARDED, FAILED_RELOAD)) {
            var other = UUID.randomUUID();
            tracker.request(other, 0);
            assertEquals(Change.failed, tracker.status(other, status), status.name());
            assertEquals(Phase.failed, tracker.phase(other));
        }
    }

    @Test void aFailedDownloadIsOfferedAgainAtMostOncePerMinute() {
        assertEquals(Step.offerAndWait, tracker.request(player, 0));
        tracker.status(player, FAILED_DOWNLOAD);
        assertEquals(Step.showList, tracker.request(player, 1));
        assertEquals(Step.showList, tracker.request(player, minute - 1));
        assertEquals(Step.offerAndWait, tracker.request(player, minute));
        tracker.status(player, FAILED_DOWNLOAD);
        assertEquals(Step.showList, tracker.request(player, minute + 5), "The minute counts from the latest offer.");
        assertEquals(Step.offerAndWait, tracker.request(player, 2 * minute));
    }

    @Test void aDownloadThatNeverReportsIsRetriedAfterAMinute() {
        assertEquals(Step.offerAndWait, tracker.request(player, 0));
        assertEquals(Step.keepWaiting, tracker.request(player, minute - 1));
        assertEquals(Step.offerAndWait, tracker.request(player, minute));
    }

    @Test void aPackThatLaterFailsToReloadIsRetriedLikeAnyFailure() {
        tracker.request(player, 0);
        tracker.status(player, SUCCESSFULLY_LOADED);
        assertEquals(Change.failed, tracker.status(player, FAILED_RELOAD));
        assertEquals(Step.showList, tracker.request(player, 1));
        assertEquals(Step.offerAndWait, tracker.request(player, minute));
    }

    @Test void statusesFromConnectionsThatWereNeverOfferedAreIgnored() {
        assertEquals(Change.none, tracker.status(player, SUCCESSFULLY_LOADED));
        assertEquals(Phase.idle, tracker.phase(player));
    }

    @Test void theBackToMapChoiceIsOnlyAvailableWhileTheMapIsLoadingOrLoaded() {
        assertFalse(tracker.canShowMap(player));
        tracker.request(player, 0);
        assertTrue(tracker.canShowMap(player));
        tracker.status(player, FAILED_DOWNLOAD);
        assertFalse(tracker.canShowMap(player));
    }

    @Test void forgettingAConnectionStartsItOverAndPlayersAreIndependent() {
        var other = UUID.randomUUID();
        tracker.request(player, 0);
        tracker.status(player, DECLINED);
        assertEquals(Step.offerAndWait, tracker.request(other, 0));
        tracker.forget(player);
        assertEquals(Step.offerAndWait, tracker.request(player, 1));
        tracker.clear();
        assertEquals(Phase.idle, tracker.phase(other));
    }
}
