package org.thehill.hill175.minigames.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class MinigameTransportTest {
    @TempDir Path directory;
    private final UUID boot = UUID.randomUUID();
    private final long now = System.currentTimeMillis();
    private final byte[] cookie = new byte[32];
    private final MatchRoster.Member java = new MatchRoster.Member(UUID.randomUUID(), "Player",
            "", Base64.getEncoder().encodeToString(cookie));
    private final MatchRoster.Member bedrock = new MatchRoster.Member(UUID.randomUUID(), ".Player", "12345", "");
    private final MatchRoster match = new MatchRoster(boot, "spleef", now + 10000, List.of(java, bedrock));

    @Test void onlyOneHubCanPublishAndAnInterruptedBackendDoesNotResumeOldAdmissions() throws Exception {
        MatchMailbox mailbox = new MatchMailbox(directory);
        mailbox.begin(boot);
        assertEquals(boot, mailbox.liveBackend(System.currentTimeMillis()));
        try (var pool = Executors.newFixedThreadPool(4)) {
            Callable<Boolean> publish = () -> mailbox.publish(match);
            var results = pool.invokeAll(List.of(publish, publish, publish, publish));
            int accepted = 0;
            for (var result : results) if (result.get()) accepted++;
            assertEquals(1, accepted);
        }
        assertEquals(match, mailbox.read());
        assertNull(mailbox.liveBackend(now + 30000));
        mailbox.begin(UUID.randomUUID());
        assertNull(mailbox.read());
        mailbox.stop();
        try (var files = Files.list(directory)) {
            assertEquals(0, files.count());
        }
    }

    @Test void offlineJavaNeedsTheCookieEvenWithTheRightProfileAndMayUseAReservedHubUuid() {
        Arrivals window = new Arrivals(match);
        assertNull(window.candidate("player", now));
        var member = window.candidate(java.name(), now);
        assertFalse(window.prove(member, java.id(), null, false, true, null, now));
        assertFalse(window.prove(member, java.id(), null, false, false, cookie, now));
        assertFalse(window.prove(member, java.id(), null, false, true, new byte[]{1}, now));
        assertFalse(window.prove(member, UUID.randomUUID(), null, true, true, cookie, now));
        assertTrue(window.prove(member, UUID.randomUUID(), null, false, true, cookie, now));
        assertFalse(window.prove(member, java.id(), null, false, true, cookie, now));
        assertTrue(window.join(java.id(), now));
        assertFalse(window.join(java.id(), now));
        assertNull(window.candidate(java.name(), now));
    }

    @Test void bedrockNeedsItsOwnFloodgateIdentityAndAllArrivalsStartPromptly() {
        Arrivals window = new Arrivals(match);
        assertFalse(window.prove(bedrock, bedrock.id(), null, false, true, cookie, now));
        assertFalse(window.prove(bedrock, bedrock.id(), "54321", false, false, null, now));
        assertFalse(window.prove(bedrock, UUID.randomUUID(), bedrock.xuid(), false, false, null, now));
        assertFalse(window.prove(java, java.id(), bedrock.xuid(), false, true, cookie, now));
        assertTrue(window.prove(bedrock, bedrock.id(), bedrock.xuid(), false, false, null, now));
        assertTrue(window.join(bedrock.id(), now));
        assertFalse(window.ready(now));
        assertTrue(window.prove(java, java.id(), null, true, true, cookie, now));
        assertTrue(window.join(java.id(), now));
        assertTrue(window.ready(now));
        window.seal();
        assertFalse(window.ready(now));
    }

    @Test void arrivalDeadlineClosesEvenWhenNoClientConnects() {
        Arrivals window = new Arrivals(match);
        assertTrue(window.ready(match.expires()));
        assertNull(window.candidate(java.name(), match.expires()));
        assertFalse(window.prove(java, java.id(), null, true, true, cookie, match.expires()));
    }
}
