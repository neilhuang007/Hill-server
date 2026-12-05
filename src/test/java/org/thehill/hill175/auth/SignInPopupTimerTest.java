package org.thehill.hill175.auth;

import org.bukkit.Server;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SignInPopupTimerTest {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final List<Task> tasks = new ArrayList<>();
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicBoolean wanted = new AtomicBoolean(true);

    SignInPopupTimerTest() {
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        doAnswer(invocation -> {
            Task task = new Task(invocation.getArgument(1, Runnable.class), invocation.getArgument(2, Long.class));
            tasks.add(task);
            BukkitTask handle = mock(BukkitTask.class);
            doAnswer(cancel -> { task.cancelled = true; return null; }).when(handle).cancel();
            return handle;
        }).when(scheduler).runTaskLater(eq(plugin), any(Runnable.class), anyLong());
    }

    private SignInPopupTimer timer(boolean bedrock) {
        return new SignInPopupTimer(plugin, bedrock, wanted::get, opened::incrementAndGet);
    }

    private List<Long> pending() {
        return tasks.stream().filter(task -> !task.cancelled && !task.ran).map(task -> task.ticks).toList();
    }

    private void runPending() {
        for (Task task : List.copyOf(tasks)) {
            if (task.cancelled || task.ran) continue;
            task.ran = true;
            task.run.run();
        }
    }

    @Test
    void theFallbackIsArmedAtStartAndReplacedWhenTheClientLoads() {
        SignInPopupTimer timer = timer(false);
        timer.start();
        assertEquals(List.of(SignInPopupTimer.FALLBACK_TICKS), pending());
        timer.clientLoaded();
        assertEquals(List.of(SignInPopupTimer.JAVA_OPEN_TICKS), pending());
        runPending();
        assertEquals(1, opened.get());
        assertTrue(timer.shownAutomatically());
    }

    @Test
    void bedrockWaitsAnExtraTwentyTicksAfterTheClientLoads() {
        SignInPopupTimer timer = timer(true);
        timer.start();
        timer.clientLoaded();
        assertEquals(List.of(SignInPopupTimer.JAVA_OPEN_TICKS + 20L), pending());
    }

    @Test
    void theAutomaticPopupShowsOnlyOncePerConnection() {
        SignInPopupTimer timer = timer(false);
        timer.start();
        runPending();
        timer.clientLoaded();
        assertEquals(List.of(), pending());
        runPending();
        assertEquals(1, opened.get());
    }

    @Test
    void reopeningIsExplicitAndRepeatable() {
        SignInPopupTimer timer = timer(false);
        timer.start();
        runPending();
        timer.reopen(5L);
        assertEquals(List.of(5L), pending());
        runPending();
        timer.reopen(5L);
        runPending();
        assertEquals(3, opened.get());
    }

    @Test
    void nothingOpensWhenThePlayerIsNoLongerWaitingOrTheTimerWasCancelled() {
        SignInPopupTimer timer = timer(false);
        timer.start();
        wanted.set(false);
        runPending();
        assertEquals(0, opened.get());
        assertFalse(timer.shownAutomatically());
        wanted.set(true);
        timer.clientLoaded();
        timer.cancel();
        runPending();
        timer.reopen(1L);
        timer.clientLoaded();
        assertEquals(List.of(), pending());
        assertEquals(0, opened.get());
    }

    private static final class Task {
        private final Runnable run;
        private final long ticks;
        private boolean cancelled;
        private boolean ran;

        private Task(Runnable run, long ticks) {
            this.run = run;
            this.ticks = ticks;
        }
    }
}
