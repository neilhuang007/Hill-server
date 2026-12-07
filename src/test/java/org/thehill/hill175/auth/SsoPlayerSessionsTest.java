package org.thehill.hill175.auth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.ScoreboardManager;
import org.bukkit.scoreboard.Team;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.auth.sso.MicrosoftSsoService;
import org.thehill.hill175.auth.sso.MicrosoftSsoService.SignInLink;
import org.thehill.hill175.auth.sso.SsoException;
import org.thehill.hill175.auth.sso.VerifiedSession;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsoPlayerSessionsTest {
    private static final String PARTICIPANT = "entra:tenant:student";

    @Test
    void javaSignInLinkShowsAButtonAndOpensTheIssuedTicket() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String url = "https://school.example/auth/start?ticket=test";
        when(f.backend.beginLink(any(), anyString(), eq("Builder"))).thenReturn(
                new SignInLink(url, f.clock.now.plusSeconds(300)));
        f.sessions.requestLink(player, false);
        verify(player).sendMessage(argThat((Component message) ->
                message.children().stream().anyMatch(child ->
                        child instanceof TextComponent label
                                && label.content().equals("[Sign in with Microsoft]")
                                && ClickEvent.openUrl(url).equals(child.clickEvent()))));
    }

    @Test
    void theSignInLinkIsRepeatedInChatEveryTwentySecondsUntilItExpires() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String url = "https://school.example/auth/start?ticket=test";
        when(f.backend.beginLink(any(), anyString(), eq("Builder"))).thenReturn(new SignInLink(url, f.clock.now.plusSeconds(300)));
        f.sessions.requestLink(player, false);
        f.sessions.remindLink(player);
        verify(player, org.mockito.Mockito.times(1)).sendMessage(argThat((Component message) -> opens(message, url)));
        f.clock.now = f.clock.now.plusSeconds(21);
        f.sessions.remindLink(player);
        verify(player, org.mockito.Mockito.times(2)).sendMessage(argThat((Component message) -> opens(message, url)));
        f.clock.now = f.clock.now.plusSeconds(240);
        f.sessions.remindLink(player);
        verify(player, org.mockito.Mockito.times(2)).sendMessage(argThat((Component message) -> opens(message, url)));
        verify(player).sendMessage(argThat((Component message) -> message.children().stream().anyMatch(child ->
                ClickEvent.runCommand("/verify").equals(child.clickEvent()))));
    }

    private static boolean opens(Component message, String url) {
        return message.children().stream().anyMatch(child -> ClickEvent.openUrl(url).equals(child.clickEvent()));
    }

    @Test
    void permanentlyAssignedAdministratorJoinsWithTheirPersonalPassword() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        var direct = new VerifiedSession(PARTICIPANT, "Hill Name", Instant.MAX,
                org.thehill.hill175.access.ServerRole.ADMINISTRATOR, VerifiedSession.Origin.ADMIN_GRANT);
        when(f.backend.assignedAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), "Builder"))
                .thenReturn(java.util.Optional.of(direct));
        when(f.backend.hasAdministratorPassword(anyString(), eq(direct))).thenReturn(true);
        f.sessions.connect(player);
        assertEquals(SsoPlayerSessions.Step.LOGIN, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.login(player);
        assertEquals(direct, f.sessions.session(player).orElseThrow());
        assertEquals(List.of(player), f.admitted);
        assertTrue(f.setup.isEmpty());
    }

    @Test
    void firstMicrosoftSignInWaitsForMainThreadButDoesNotRequireAPassword() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        UUID connection = f.queueBrowserSignIn(player);
        f.pollBrowser();
        assertEquals(1, f.worker.tasks.size());
        verify(f.backend, never()).finishBrowserSignIn(any(UUID.class));
        assertTrue(f.sessions.session(player).isEmpty());
        assertTrue(f.admitted.isEmpty());
        f.worker.runNext();
        verify(f.backend).finishBrowserSignIn(connection);
        assertTrue(f.sessions.session(player).isEmpty());
        f.main.remove().run();
        assertEquals(PARTICIPANT, f.sessions.session(player).orElseThrow().participantKey());
        assertFalse(f.sessions.session(player).orElseThrow().viaPassword());
        assertEquals(List.of(player), f.admitted);
        assertTrue(f.setup.isEmpty());
        verify(f.backend, never()).savePassword(anyString(), any(), any(), anyBoolean());
    }

    @Test
    void enrolledPlayerCanUseMicrosoftWithoutResetOrUsePasswordAfterReconnect() {
        Fixture f = new Fixture();
        when(f.backend.hasPassword(anyString())).thenReturn(true);
        Player player = f.player("Builder");
        f.sessions.connect(player);
        assertEquals(SsoPlayerSessions.Step.LOGIN, f.sessions.step(player));
        f.sessions.requestLink(player, false);
        f.finishBrowser(player);
        assertFalse(f.sessions.session(player).orElseThrow().viaPassword());
        verify(f.backend, never()).savePassword(anyString(), any(), any(), anyBoolean());

        f.sessions.disconnect(player);
        f.sessions.connect(player);
        assertEquals(SsoPlayerSessions.Step.LOGIN, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.login(player);
        assertTrue(f.sessions.session(player).orElseThrow().viaPassword());
        verify(f.backend).beginLink(any(), anyString(), anyString());
    }

    @Test
    void administratorSetsAPersonalPasswordWithoutSchoolVerification() {
        Fixture f = new Fixture();
        Player player = f.player("Visitor");
        f.sessions.connect(player);
        VerifiedSession administrator = VerifiedSession.administrator(player.getUniqueId(), player.getName());
        when(f.backend.passwordAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), player.getName())).thenReturn(administrator);
        f.sessions.admitAdministrator(player);
        assertTrue(f.sessions.session(player).isEmpty());
        assertEquals(SsoPlayerSessions.Step.CREATE_PASSWORD, f.sessions.step(player));
        f.register(player);
        assertEquals(administrator, f.sessions.session(player).orElseThrow());
        assertEquals(List.of(player), f.admitted);
        assertTrue(f.setup.isEmpty());
        f.sessions.disconnect(player);
        f.sessions.connect(player);
        assertTrue(f.sessions.session(player).isEmpty());
    }

    @Test
    void rejectsAQueuedBrowserResultAfterRejoinWithTheSameMinecraftUuid() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        UUID oldConnection = f.queueBrowserSignIn(player);
        f.worker.runNext();
        f.sessions.disconnect(player);
        f.sessions.connect(player);
        f.main.remove().run();
        assertTrue(f.sessions.session(player).isEmpty());
        assertTrue(f.admitted.isEmpty());
        verify(f.backend).cancel(oldConnection);
        assertNotEquals(oldConnection, f.queueBrowserSignIn(player));
        f.worker.runNext();
        f.main.remove().run();
        assertEquals(List.of(player), f.admitted);
    }

    @Test
    void linkedJavaAndBedrockAccountsCannotPlayConcurrentlyAsTwoPeople() {
        Fixture f = new Fixture();
        Player java = f.player("JavaBuilder");
        Player bedrock = f.player(".BedrockBuilder");
        f.sessions.connect(java);
        f.sessions.connect(bedrock);
        f.finishBrowser(java);
        f.finishBrowser(bedrock);
        assertTrue(f.sessions.session(java).isPresent());
        assertTrue(f.sessions.session(bedrock).isEmpty());
        f.sessions.disconnect(java);
        f.finishBrowser(bedrock);
        assertEquals(PARTICIPANT, f.sessions.session(bedrock).orElseThrow().participantKey());
    }

    @Test
    void aConnectedPlayerKeepsTheSessionPastTheFirstLease() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.finishBrowser(player);
        Instant firstExpiry = f.sessions.session(player).orElseThrow().expiresAt();
        f.sessions.expireSessions(ignored -> fail("A healthy session must not be closed."));
        verify(f.backend, never()).requireParticipantAdmission(anyString());
        assertEquals(firstExpiry, f.sessions.session(player).orElseThrow().expiresAt());
        f.clock.now = firstExpiry.minusSeconds(120);
        f.sessions.expireSessions(ignored -> fail("A renewable session must not be closed."));
        verify(f.backend).requireParticipantAdmission(PARTICIPANT);
        f.clock.now = firstExpiry.plusSeconds(600);
        assertTrue(f.sessions.session(player).orElseThrow().expiresAt().isAfter(f.clock.now));
        f.sessions.expireSessions(ignored -> fail("A renewed session must not be closed."));
        verify(player, never()).kick(any(Component.class));
    }

    @Test
    void renewalStillRemovesAPlayerWhoseIdentityIsNoLongerAdmitted() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.finishBrowser(player);
        doThrow(new SsoException("This Hill account is banned from this server.")).when(f.backend).requireParticipantAdmission(PARTICIPANT);
        f.clock.now = f.clock.now.plusSeconds(1700);
        List<Player> savedBeforeClosing = new ArrayList<>();
        doAnswer(ignored -> {
            assertEquals(List.of(player), savedBeforeClosing);
            return null;
        }).when(player).kick(any(Component.class));
        f.sessions.expireSessions(savedBeforeClosing::add);
        verify(player).kick(any(Component.class));
        assertTrue(f.sessions.session(player).isEmpty());
    }

    @Test
    void administratorSessionsAreNeverRenewedOrChecked() {
        Fixture f = new Fixture();
        Player player = f.player("Visitor");
        f.sessions.connect(player);
        var administrator = VerifiedSession.administrator(player.getUniqueId(), player.getName());
        when(f.backend.passwordAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), player.getName()))
                .thenReturn(administrator);
        f.sessions.admitAdministrator(player);
        f.register(player);
        f.clock.now = f.clock.now.plusSeconds(86_400);
        f.sessions.expireSessions(ignored -> fail("An administrator must stay connected."));
        verify(f.backend, never()).requireParticipantAdmission(anyString());
        assertTrue(f.sessions.session(player).isPresent());
    }

    @Test
    void expiryRevokesAuthorizationImmediatelyAndThenClosesTheConnection() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        doReturn(new VerifiedSession(PARTICIPANT, "Staff Member",
                f.clock.now.plusSeconds(1800), org.thehill.hill175.access.ServerRole.STAFF)).when(f.backend).finishBrowserSignIn(any());
        f.finishBrowser(player);
        f.clock.now = f.clock.now.plusSeconds(1600);
        f.sessions.expireSessions(ignored -> fail("The verified role is still current."));
        f.clock.now = f.clock.now.plusSeconds(200);
        assertTrue(f.sessions.session(player).isEmpty());
        List<Player> savedBeforeClosing = new ArrayList<>();
        doAnswer(ignored -> {
            assertEquals(List.of(player), savedBeforeClosing);
            return null;
        }).when(player).kick(any(Component.class));
        f.sessions.expireSessions(savedBeforeClosing::add);
        verify(player).kick(any(Component.class));
    }

    @Test
    void theSignInLinkIsReusedUntilItIsNearlyOutOfTime() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String first = f.sessions.prompt(player).orElseThrow().url();
        assertEquals(first, f.sessions.prompt(player).orElseThrow().url());
        f.sessions.requestLink(player, false);
        verify(f.backend, times(1)).beginLink(any(), anyString(), anyString());
        f.clock.now = f.clock.now.plusSeconds(250);
        String second = f.sessions.prompt(player).orElseThrow().url();
        assertNotEquals(first, second);
        verify(f.backend, times(2)).beginLink(any(), anyString(), anyString());
    }

    @Test
    void aVerifiedBrowserResultIsNotDiscardedWhenTheLinkIsNearExpiry() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String first = f.sessions.prompt(player).orElseThrow().url();
        UUID connection = f.linkConnections.get(player.getName());
        f.browserResults.add(connection);
        f.clock.now = f.clock.now.plusSeconds(250);
        assertEquals(first, f.sessions.prompt(player).orElseThrow().url());
        verify(f.backend).beginLink(any(), anyString(), anyString());
        f.finishBrowser(player);
        assertTrue(f.sessions.session(player).isPresent());
    }

    @Test
    void aLinkTheServiceHasDroppedIsReplacedEvenWithTimeLeft() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String first = f.sessions.prompt(player).orElseThrow().url();
        when(f.backend.hasPendingLink(any(UUID.class))).thenReturn(false);
        assertNotEquals(first, f.sessions.prompt(player).orElseThrow().url());
    }

    @Test
    void passwordResetAlwaysRequestsANewLinkAndAsksForTheResetPrompt() {
        Fixture f = new Fixture();
        when(f.backend.hasPassword(anyString())).thenReturn(true);
        Player player = f.player("Builder");
        f.sessions.connect(player);
        assertEquals(SsoPlayerSessions.Step.LOGIN, f.sessions.step(player));
        assertEquals(null, f.sessions.prompt(player).orElseThrow().url());
        f.sessions.requestLink(player, true);
        f.browserResults.add(f.linkConnections.get(player.getName()));
        f.sessions.requestLink(player, true);
        f.pollBrowser();
        assertTrue(f.worker.tasks.isEmpty());
        verify(f.backend, times(2)).beginLink(any(), anyString(), anyString());
        SsoPlayerSessions.Prompt prompt = f.sessions.prompt(player).orElseThrow();
        assertEquals(SsoPlayerSessions.Step.VERIFY_SCHOOL, prompt.step());
        assertTrue(prompt.resetting());
        int formsBeforeCallback = f.setup.size();
        f.finishBrowser(player);
        assertEquals(formsBeforeCallback + 1, f.setup.size());
        assertEquals(SsoPlayerSessions.Step.CREATE_PASSWORD, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.register(player);
        verify(f.backend).savePassword(eq("java:" + player.getUniqueId()), any(), any(char[].class), eq(true));
        assertEquals(List.of(player), f.admitted);
    }

    @Test
    void explicitPasswordResetForAnUnenrolledAliasSavesWithoutReplacing() {
        Fixture f = new Fixture();
        Player player = f.player(".BedrockBuilder");
        f.sessions.connect(player);
        f.sessions.requestLink(player, true);
        f.finishBrowser(player);
        assertEquals(SsoPlayerSessions.Step.CREATE_PASSWORD, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.register(player);
        verify(f.backend).savePassword(eq("bedrock:123456"), any(), any(char[].class), eq(false));
        assertEquals(List.of(player), f.admitted);
    }

    @Test
    void aRateLimitedLinkIsRetriedAutomaticallyAndThenOpensThePopup() {
        Fixture f = new Fixture();
        when(f.backend.linkCooldown(anyString())).thenReturn(Duration.ofSeconds(8), Duration.ZERO);
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.announce(player);
        verify(f.backend, never()).beginLink(any(), anyString(), anyString());
        assertTrue(f.setup.isEmpty());
        f.runDelayed(8_000 / 50 + 10);
        verify(f.backend, times(1)).beginLink(any(), anyString(), anyString());
        f.runDelayed(1L);
        assertEquals(List.of(player), f.setup);
    }

    @Test
    void javaPopupOpensOnceAfterTheClientHasLoaded() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.clientLoaded(player);
        assertTrue(f.setup.isEmpty());
        f.runDelayed(SignInPopupTimer.JAVA_OPEN_TICKS);
        assertEquals(List.of(player), f.setup);
        f.sessions.clientLoaded(player);
        assertEquals(List.of(), f.pendingDelays());
        f.runAllDelayed();
        assertEquals(List.of(player), f.setup);
    }

    @Test
    void bedrockPopupWaitsLongerAfterTheClientHasLoaded() {
        Fixture f = new Fixture();
        Player player = f.player(".BedrockBuilder");
        f.sessions.connect(player);
        assertTrue(f.sessions.isBedrockConnection(player));
        f.sessions.clientLoaded(player);
        assertTrue(f.pendingDelays().contains(SignInPopupTimer.BEDROCK_OPEN_TICKS));
        assertFalse(f.pendingDelays().contains(SignInPopupTimer.JAVA_OPEN_TICKS));
        f.runDelayed(SignInPopupTimer.BEDROCK_OPEN_TICKS);
        assertEquals(List.of(player), f.setup);
    }

    @Test
    void theFallbackTimerOpensThePopupWhenTheClientNeverReports() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.runDelayed(SignInPopupTimer.FALLBACK_TICKS);
        assertEquals(List.of(player), f.setup);
    }

    @Test
    void administratorEntryCancelsEveryPendingPopup() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.clientLoaded(player);
        var administrator = VerifiedSession.administrator(player.getUniqueId(), player.getName());
        when(f.backend.passwordAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), player.getName()))
                .thenReturn(administrator);
        f.sessions.admitAdministrator(player);
        f.register(player);
        assertEquals(List.of(), f.pendingDelays());
        f.runAllDelayed();
        assertTrue(f.setup.isEmpty());
    }

    @Test
    void resultDisappearingAfterThePollDoesNotAdmitAndReopensThePopup() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        UUID connection = f.queueBrowserSignIn(player);
        f.browserResults.remove(connection);
        f.worker.runNext();
        f.main.remove().run();
        assertTrue(f.admitted.isEmpty());
        assertTrue(f.sessions.session(player).isEmpty());
        assertTrue(f.setup.isEmpty());
        f.runDelayed(5L);
        assertEquals(List.of(player), f.setup);
        assertEquals(Fixture.NO_BROWSER_RESULT, f.sessions.prompt(player).orElseThrow().notice());
        assertEquals(null, f.sessions.prompt(player).orElseThrow().notice());
    }

    @Test
    void aPendingLinkWithoutABrowserResultDoesNotQueueWorkerOrAdmit() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        assertFalse(f.sessions.prompt(player).orElseThrow().linkOnlyPreview());
        f.pollBrowser();
        verify(f.backend).browserVerified(f.linkConnections.get(player.getName()));
        verify(f.backend, never()).finishBrowserSignIn(any(UUID.class));
        assertTrue(f.worker.tasks.isEmpty());
        assertTrue(f.main.isEmpty());
        assertTrue(f.admitted.isEmpty());
    }

    @Test
    void linkOnlyPreviewNeverConsumesABrowserResult() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        System.setProperty("hill175.preview.linkOnly", "true");
        try {
            f.sessions.connect(player);
            SsoPlayerSessions.Prompt prompt = f.sessions.prompt(player).orElseThrow();
            assertTrue(prompt.linkOnlyPreview());
            assertTrue(prompt.url().startsWith("https://login.example/preview"));
            when(f.backend.browserVerified(any(UUID.class))).thenReturn(true);
            f.pollBrowser();
            assertTrue(f.worker.tasks.isEmpty());
            assertTrue(f.admitted.isEmpty());
            verify(f.backend, never()).beginLink(any(), anyString(), anyString());
            verify(f.backend, never()).finishBrowserSignIn(any(UUID.class));
        } finally {
            System.clearProperty("hill175.preview.linkOnly");
        }
    }

    @Test
    void authenticationDoesNotRevealPlayersToAnUnauthenticatedViewer() {
        Fixture f = new Fixture();
        Player verified = f.player("Builder");
        Player unverified = f.player("Visitor");
        f.sessions.connect(verified);
        f.sessions.connect(unverified);
        f.finishBrowser(verified);
        verify(unverified, never()).showPlayer(f.plugin, verified);
        verify(verified).setVisibleByDefault(false);
        assertFalse(f.sessions.session(unverified).isPresent());
    }

    @Test
    void closingTheControllerInvalidatesQueuedBrowserCallbacks() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.queueBrowserSignIn(player);
        f.worker.runNext();
        f.sessions.close();
        f.main.remove().run();
        assertTrue(f.admitted.isEmpty());
    }

    private static final class Fixture {
        private static final String NO_BROWSER_RESULT = "The browser result is no longer available.";
        private final JavaPlugin plugin = mock(JavaPlugin.class);
        private final MicrosoftSsoService backend = mock(MicrosoftSsoService.class);
        private final List<Player> online = new ArrayList<>();
        private final List<Player> admitted = new ArrayList<>();
        private final List<Player> setup = new ArrayList<>();
        private final ArrayDeque<Runnable> main = new ArrayDeque<>();
        private final ManualExecutor worker = new ManualExecutor();
        private final MutableClock clock = new MutableClock();
        private final List<Delayed> delayed = new ArrayList<>();
        private final Map<String, UUID> linkConnections = new HashMap<>();
        private final Set<UUID> browserResults = new HashSet<>();
        private final SsoPlayerSessions sessions;
        private int linkCount;

        private Fixture() {
            Server server = mock(Server.class);
            when(plugin.getServer()).thenReturn(server);
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            doReturn(online).when(server).getOnlinePlayers();
            ScoreboardManager manager = mock(ScoreboardManager.class);
            when(server.getScoreboardManager()).thenReturn(manager);
            when(manager.getNewScoreboard()).thenAnswer(ignored -> {
                Scoreboard board = mock(Scoreboard.class);
                when(board.registerNewTeam(anyString())).thenAnswer(invocation -> mock(Team.class));
                return board;
            });
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(server.getScheduler()).thenReturn(scheduler);
            doAnswer(invocation -> {
                main.add(invocation.getArgument(1, Runnable.class));
                return mock(BukkitTask.class);
            }).when(scheduler).runTask(eq(plugin), any(Runnable.class));
            doAnswer(invocation -> {
                Delayed task = new Delayed(invocation.getArgument(1, Runnable.class), invocation.getArgument(2, Long.class));
                delayed.add(task);
                BukkitTask handle = mock(BukkitTask.class);
                doAnswer(cancel -> { task.cancelled = true; return null; }).when(handle).cancel();
                return handle;
            }).when(scheduler).runTaskLater(eq(plugin), any(Runnable.class), anyLong());
            when(backend.beginLink(any(UUID.class), anyString(), anyString())).thenAnswer(invocation -> {
                linkConnections.put(invocation.getArgument(2), invocation.getArgument(0));
                return new SignInLink("https://login.example/auth/start?ticket=" + (++linkCount), clock.now.plusSeconds(300));
            });
            when(backend.previewLink(any(UUID.class), anyString(), anyString())).thenAnswer(ignored ->
                    new SignInLink("https://login.example/preview/" + (++linkCount), clock.now.plusSeconds(300)));
            when(backend.hasPendingLink(any(UUID.class))).thenReturn(true);
            when(backend.browserVerified(any(UUID.class))).thenAnswer(invocation ->
                    browserResults.contains(invocation.getArgument(0, UUID.class)));
            doAnswer(invocation -> {
                browserResults.remove(invocation.getArgument(0, UUID.class));
                return null;
            }).when(backend).cancel(any(UUID.class));
            when(backend.finishBrowserSignIn(any(UUID.class))).thenAnswer(invocation -> {
                if (!browserResults.remove(invocation.getArgument(0, UUID.class))) throw new SsoException(NO_BROWSER_RESULT);
                return new VerifiedSession(PARTICIPANT, "Student Name", clock.now.plusSeconds(1800));
            });
            when(backend.savePassword(anyString(), any(VerifiedSession.class), any(char[].class), anyBoolean()))
                    .thenAnswer(invocation -> invocation.getArgument(1));
            when(backend.beginAdministratorSetup(any(), anyString(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(2, VerifiedSession.class).withExpiry(clock.now.plusSeconds(300)));
            when(backend.login(anyString(), any(char[].class), any(VerifiedSession.class)))
                    .thenAnswer(invocation -> invocation.getArgument(2));
            when(backend.login(anyString(), any(char[].class))).thenAnswer(ignored ->
                    VerifiedSession.passwordLogin(PARTICIPANT, "Student Name", clock.now.plusSeconds(1800)));
            sessions = new SsoPlayerSessions(plugin, backend,
                    player -> player.getName().startsWith(".") ? "bedrock:123456" : "java:" + player.getUniqueId(),
                    (player, identity) -> admitted.add(player), worker, clock, setup::add);
        }

        private List<Long> pendingDelays() {
            return delayed.stream().filter(task -> !task.cancelled && !task.ran).map(task -> task.ticks).toList();
        }

        private void runDelayed(long ticks) {
            Delayed task = delayed.stream().filter(candidate -> !candidate.cancelled && !candidate.ran && candidate.ticks == ticks)
                    .findFirst().orElseThrow(() -> new AssertionError("No pending task with delay " + ticks + ": " + pendingDelays()));
            task.ran = true;
            task.task.run();
        }

        private void runAllDelayed() {
            for (int index = 0; index < delayed.size(); index++) {
                Delayed task = delayed.get(index);
                if (task.cancelled || task.ran) continue;
                task.ran = true;
                task.task.run();
            }
        }

        private Player player(String name) {
            Player player = mock(Player.class);
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            when(player.getName()).thenReturn(name);
            when(player.isOnline()).thenReturn(true);
            online.add(player);
            return player;
        }

        private void register(Player player) {
            sessions.register(player, "server-secret", "server-secret");
            worker.runNext();
            main.remove().run();
        }

        private void login(Player player) {
            sessions.login(player, "server-secret");
            worker.runNext();
            main.remove().run();
        }

        private void pollBrowser() {
            sessions.expireSessions(ignored -> fail("Polling browser sign-in must not close a connection."));
        }

        private UUID queueBrowserSignIn(Player player) {
            sessions.prompt(player).orElseThrow();
            UUID connection = linkConnections.get(player.getName());
            assertNotNull(connection, "Completing browser sign-in requires an issued full link.");
            browserResults.add(connection);
            pollBrowser();
            return connection;
        }

        private void finishBrowser(Player player) {
            queueBrowserSignIn(player);
            worker.runNext();
            main.remove().run();
        }
    }

    private static final class Delayed {
        private final Runnable task;
        private final long ticks;
        private boolean cancelled;
        private boolean ran;

        private Delayed(Runnable task, long ticks) {
            this.task = task;
            this.ticks = ticks;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-09-28T20:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class ManualExecutor extends AbstractExecutorService {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        private boolean shutdown;
        void runNext() { tasks.remove().run(); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.copyOf(tasks); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && tasks.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
        @Override public void execute(Runnable command) { tasks.add(command); }
    }
}
