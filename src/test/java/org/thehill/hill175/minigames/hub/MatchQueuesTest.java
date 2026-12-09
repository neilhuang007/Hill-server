package org.thehill.hill175.minigames.hub;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchQueuesTest {
    @Test
    void keepsEachGameInJoinOrderAndCapsItsRosterAtEight() {
        MatchQueues queues = new MatchQueues();
        List<UUID> roster = new ArrayList<>();
        for (int index = 0; index < MatchQueues.CAPACITY; index++) {
            UUID player = UUID.randomUUID();
            roster.add(player);
            assertTrue(queues.join(Minigame.TNT_RUN, player));
        }

        assertFalse(queues.join(Minigame.TNT_RUN, UUID.randomUUID()));
        assertFalse(queues.join(Minigame.SPLEEF, roster.getFirst()));
        assertEquals(roster, queues.roster(Minigame.TNT_RUN));
        assertTrue(queues.roster(Minigame.SPLEEF).isEmpty());

        UUID removed = roster.remove(2);
        queues.leave(removed);
        assertTrue(queues.join(Minigame.TNT_RUN, removed));
        roster.add(removed);
        assertEquals(roster, queues.roster(Minigame.TNT_RUN));
    }

    @Test
    void givesTheEarliestReadyGamePriorityUntilItFallsBelowTwo() {
        MatchQueues queues = new MatchQueues();
        UUID first = UUID.randomUUID();

        queues.join(Minigame.BLOCK_PARTY, UUID.randomUUID());
        queues.join(Minigame.TNT_JUMP, first);
        assertNull(queues.next(game -> true));

        queues.join(Minigame.TNT_JUMP, UUID.randomUUID());
        queues.join(Minigame.BLOCK_PARTY, UUID.randomUUID());
        assertEquals(Minigame.TNT_JUMP, queues.next(game -> true));

        queues.leave(first);
        queues.join(Minigame.TNT_JUMP, first);
        assertEquals(Minigame.BLOCK_PARTY, queues.next(game -> true));
    }

    @Test
    void startsAnotherReadyGameWhileOneArenaIsOccupied() {
        MatchQueues queues = new MatchQueues();
        List<UUID> spleef = List.of(UUID.randomUUID(), UUID.randomUUID());
        spleef.forEach(player -> queues.join(Minigame.SPLEEF, player));
        queues.join(Minigame.TNT_RUN, UUID.randomUUID());
        queues.join(Minigame.TNT_RUN, UUID.randomUUID());

        assertEquals(Minigame.SPLEEF, queues.next(game -> true));

        assertEquals(Minigame.TNT_RUN, queues.next(game -> game != Minigame.SPLEEF));
        assertEquals(spleef, queues.roster(Minigame.SPLEEF));
    }
}
