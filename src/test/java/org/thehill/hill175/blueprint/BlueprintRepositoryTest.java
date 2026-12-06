package org.thehill.hill175.blueprint;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlueprintRepositoryTest {
    @TempDir Path folder;

    private static BlueprintRepository.Submission waiting() {
        var change = new BlockChange(new BlockPosition(3, 64, 3), TestBlocks.block("minecraft:grass_block[snowy=false]"),
                TestBlocks.block("minecraft:bricks"));
        return new BlueprintRepository.Submission(UUID.randomUUID(), UUID.randomUUID(), "student-a", "A small tower", "0",
                Instant.now(), BlueprintRepository.Status.PENDING, "", "", List.of(change));
    }

    private static BlueprintRepository.Status statusOf(BlueprintRepository repository, UUID id) throws Exception {
        return repository.summaries().stream().filter(summary -> summary.id().equals(id)).findFirst().orElseThrow().status();
    }

    @Test
    void aNewRequestIsVisibleAtOnceAndLaterSurvivesARestart() throws Exception {
        var repository = new BlueprintRepository(folder);
        var submission = waiting();

        var saved = repository.createLater(submission);

        assertEquals(BlueprintRepository.Status.PENDING, statusOf(repository, submission.id()), "Waiting in memory before the disk write ends.");
        assertNotNull(repository.cached(submission.id()));
        saved.join();
        repository.close();

        var reopened = new BlueprintRepository(folder);
        assertEquals(BlueprintRepository.Status.PENDING, statusOf(reopened, submission.id()));
        assertEquals(submission.changes(), reopened.read(submission.id()).changes());
        reopened.close();
    }

    @Test
    void aDecisionIsVisibleAtOnceAndIsOnDiskOnceItsFutureEnds() throws Exception {
        var repository = new BlueprintRepository(folder);
        var submission = waiting();
        repository.createLater(submission).join();

        var decided = repository.decideLater(submission.id(), BlueprintRepository.Status.REJECTED, "reviewer", "Needs a roof");

        assertEquals(BlueprintRepository.Status.REJECTED, statusOf(repository, submission.id()));
        assertEquals("Needs a roof", decided.join().reason());
        repository.close();
        var reopened = new BlueprintRepository(folder);
        assertEquals(BlueprintRepository.Status.REJECTED, statusOf(reopened, submission.id()));
        reopened.close();
    }

    @Test
    void aRequestCannotBeDecidedTwiceOrCreatedTwice() throws Exception {
        var repository = new BlueprintRepository(folder);
        var submission = waiting();
        repository.createLater(submission).join();
        repository.decideLater(submission.id(), BlueprintRepository.Status.WITHDRAWN, "student-a", "Cancelled").join();

        var again = repository.decideLater(submission.id(), BlueprintRepository.Status.APPROVED, "reviewer", "ok");
        assertThrows(CompletionException.class, again::join);
        assertThrows(CompletionException.class, () -> repository.createLater(submission).join());
        assertEquals(BlueprintRepository.Status.WITHDRAWN, statusOf(repository, submission.id()));
        repository.close();
    }

    @Test
    void anUncachedRequestIsReadOnTheGivenExecutorAndThenKept() throws Exception {
        var first = new BlueprintRepository(folder);
        var submission = waiting();
        first.createLater(submission).join();
        first.close();

        var repository = new BlueprintRepository(folder);
        assertNull(repository.cached(submission.id()), "A restarted server has not read it yet.");
        Thread[] usedBy = new Thread[1];
        Executor recording = task -> { usedBy[0] = Thread.currentThread(); task.run(); };

        var loaded = repository.load(submission.id(), recording).join();

        assertEquals(submission.changes(), loaded.changes());
        assertNotNull(usedBy[0]);
        assertNotNull(repository.cached(submission.id()));
        assertTrue(repository.exists(submission.id()));
        repository.close();
    }
}
