package org.thehill.hill175.competition;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.thehill.hill175.auth.IdentityLinker;
import org.thehill.hill175.auth.PasswordHasher;
import org.thehill.hill175.auth.SignInPopupTimer;
import org.thehill.hill175.data.CompetitionStore;
import org.thehill.hill175.model.Account;
import org.thehill.hill175.world.WorldModule;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DevelopmentSignInTest {
    @TempDir Path directory;

    @Test
    void passwordCheckRunsOffTheServerThreadAndASecondAttemptWaitsForTheFirst() {
        Fixture fixture = new Fixture(".BedrockBuilder");
        when(fixture.hasher.verify(any(), anyString(), anyString(), anyInt())).thenReturn(false);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            fixture.competition.login(fixture.player, "wrongPassword");
            fixture.competition.login(fixture.player, "wrongPassword");
            verifyNoInteractions(fixture.hasher);
            assertEquals(1, fixture.worker.queued());
            fixture.worker.runNext();
            verify(fixture.hasher).verify(any(), anyString(), anyString(), anyInt());
            ArgumentCaptor<Runnable> applied = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTask(eq(fixture.plugin), applied.capture());
            applied.getValue().run();
            fixture.competition.login(fixture.player, "wrongPassword");
            assertEquals(1, fixture.worker.queued());
        }
    }

    @Test
    void fiveWrongPasswordsLockTheAccountAndNothingIsCheckedWhileLocked() {
        Fixture fixture = new Fixture("Builder");
        when(fixture.hasher.verify(any(), anyString(), anyString(), anyInt())).thenReturn(false);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            for (int attempt = 0; attempt < 5; attempt++) {
                fixture.competition.login(fixture.player, "wrongPassword");
                fixture.worker.runNext();
                ArgumentCaptor<Runnable> applied = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler, atLeastOnce()).runTask(eq(fixture.plugin), applied.capture());
                applied.getValue().run();
            }
            fixture.competition.login(fixture.player, "wrongPassword");
            assertEquals(0, fixture.worker.queued());
        }
    }

    @Test
    void aPlayerWhoLeftWhileTheirPasswordWasBeingCheckedIsNotAdmitted() {
        Fixture fixture = new Fixture("Builder");
        when(fixture.hasher.verify(any(), anyString(), anyString(), anyInt())).thenReturn(true);
        when(fixture.player.isOnline()).thenReturn(false);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            fixture.competition.login(fixture.player, "rightPassword");
            fixture.worker.runNext();
            ArgumentCaptor<Runnable> applied = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTask(eq(fixture.plugin), applied.capture());
            applied.getValue().run();
        }
        assertTrue(!fixture.competition.isAuthenticated(fixture.player));
        verify(fixture.store, never()).recordConnection(anyString(), anyString(), eq("authenticated"));
    }

    @Test
    void aBusyPasswordWorkerRejectsTheAttemptInsteadOfBlockingTheServer() {
        Fixture fixture = new Fixture("Builder", new ManualExecutor(0));
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(mock(BukkitScheduler.class));
            fixture.competition.login(fixture.player, "rightPassword");
        }
        verifyNoInteractions(fixture.hasher);
        assertTrue(!fixture.competition.isAuthenticated(fixture.player));
    }

    @Test
    void theDevelopmentPopupOpensAfterTheClientLoadsAndBedrockWaitsLonger() {
        Fixture java = new Fixture("Builder");
        Fixture bedrock = new Fixture(".BedrockBuilder");
        for (Fixture fixture : List.of(java, bedrock)) {
            fixture.competition.bedrockCheck(player -> player.getName().startsWith("."));
            fixture.competition.hillMenu(fixture.menuOpened::add);
            fixture.competition.startDevelopmentPopup(fixture.player);
            assertEquals(List.of(SignInPopupTimer.FALLBACK_TICKS), fixture.pendingDelays());
            fixture.competition.handleClientLoaded(fixture.player);
        }
        assertEquals(List.of(SignInPopupTimer.JAVA_OPEN_TICKS), java.pendingDelays());
        assertEquals(List.of(SignInPopupTimer.BEDROCK_OPEN_TICKS), bedrock.pendingDelays());
        java.runDelayed();
        assertEquals(List.of(java.player), java.menuOpened);
        assertTrue(bedrock.menuOpened.isEmpty());
        bedrock.runDelayed();
        assertEquals(List.of(bedrock.player), bedrock.menuOpened);
    }

    @Test
    void aCancelledOrAbandonedDevelopmentPopupNeverOpens() {
        Fixture signedIn = new Fixture("Builder");
        signedIn.competition.hillMenu(signedIn.menuOpened::add);
        signedIn.competition.startDevelopmentPopup(signedIn.player);
        signedIn.competition.handleClientLoaded(signedIn.player);
        signedIn.competition.cancelDevelopmentPopup(signedIn.player);
        assertEquals(List.of(), signedIn.pendingDelays());
        signedIn.runDelayed();
        assertTrue(signedIn.menuOpened.isEmpty());

        Fixture left = new Fixture("Leaver");
        left.competition.hillMenu(left.menuOpened::add);
        left.competition.startDevelopmentPopup(left.player);
        left.competition.handleClientLoaded(left.player);
        when(left.player.isOnline()).thenReturn(false);
        left.runDelayed();
        assertTrue(left.menuOpened.isEmpty());
    }

    @Test
    void lobbyPlayersMayLookAroundButAreHeldAtTheSpawnPosition() {
        Fixture fixture = new Fixture("Builder");
        assertTrue(fixture.competition.isLobbyLocked(fixture.player));
        Location lookingAround = new Location(fixture.world, 0.5, 70, 0.5, 33f, -12f);
        assertTrue(fixture.competition.lobbyCorrection(lookingAround).isEmpty());
        Location walkingAway = new Location(fixture.world, 3.5, 70, 0.5, 33f, -12f);
        Location corrected = fixture.competition.lobbyCorrection(walkingAway).orElseThrow();
        assertEquals(0.5, corrected.getX());
        assertEquals(70.0, corrected.getY());
        assertEquals(0.5, corrected.getZ());
        assertEquals(33f, corrected.getYaw());
        assertEquals(-12f, corrected.getPitch());
        World elsewhere = mock(World.class);
        when(elsewhere.getName()).thenReturn("another_world");
        Location otherWorld = new Location(elsewhere, 0.5, 70, 0.5, 90f, 5f);
        Location back = fixture.competition.lobbyCorrection(otherWorld).orElseThrow();
        assertEquals("hill_lobby", back.getWorld().getName());
        assertEquals(90f, back.getYaw());
    }

    private final class Fixture {
        private final JavaPlugin plugin = mock(JavaPlugin.class);
        private final CompetitionStore store = mock(CompetitionStore.class);
        private final WorldModule worlds = mock(WorldModule.class);
        private final PasswordHasher hasher = mock(PasswordHasher.class);
        private final IdentityLinker linker = mock(IdentityLinker.class);
        private final Player player = mock(Player.class);
        private final World world = mock(World.class);
        private final ManualExecutor worker;
        private final List<Player> menuOpened = new ArrayList<>();
        private final List<Long> delays = new ArrayList<>();
        private final List<Runnable> tasks = new ArrayList<>();
        private final List<BukkitTask> handles = new ArrayList<>();
        private final CompetitionModule competition;

        private Fixture(String playerName) {
            this(playerName, new ManualExecutor());
        }

        private Fixture(String playerName, ManualExecutor worker) {
            this.worker = worker;
            Server server = mock(Server.class);
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(plugin.getServer()).thenReturn(server);
            when(server.getScheduler()).thenReturn(scheduler);
            doAnswer(invocation -> {
                int index = tasks.size();
                tasks.add(invocation.getArgument(1, Runnable.class));
                delays.add(invocation.getArgument(2, Long.class));
                BukkitTask handle = mock(BukkitTask.class);
                doAnswer(cancel -> { delays.set(index, -1L); return null; }).when(handle).cancel();
                handles.add(handle);
                return handle;
            }).when(scheduler).runTaskLater(eq(plugin), any(Runnable.class), anyLong());
            when(plugin.getName()).thenReturn("Hill175");
            when(plugin.namespace()).thenReturn("hill175");
            java.io.File dataFolder = directory.resolve(playerName.replace('.', '_')).toFile();
            dataFolder.mkdirs();
            when(plugin.getDataFolder()).thenReturn(dataFolder);
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            when(player.getName()).thenReturn(playerName);
            when(player.getWorld()).thenReturn(world);
            when(player.isOnline()).thenReturn(true);
            when(world.getName()).thenReturn("hill_lobby");
            when(worlds.authenticationSpawn()).thenAnswer(ignored -> new Location(world, 0.5, 70, 0.5, 180f, 0f));
            Account account = new Account(playerName.toLowerCase(java.util.Locale.ROOT), playerName, "development", "Student",
                    "salt", "hash", 10, Instant.EPOCH);
            when(store.account(account.nicknameKey())).thenReturn(Optional.of(account));
            competition = new CompetitionModule(plugin, store, worlds, hasher, linker, null, worker);
        }

        private List<Long> pendingDelays() {
            return delays.stream().filter(ticks -> ticks >= 0).toList();
        }

        private void runDelayed() {
            for (int index = 0; index < tasks.size(); index++) {
                if (delays.get(index) < 0) continue;
                delays.set(index, -1L);
                tasks.get(index).run();
            }
        }
    }

}
