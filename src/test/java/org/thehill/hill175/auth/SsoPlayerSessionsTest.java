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
import org.thehill.hill175.auth.sso.VerifiedSession;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        when(f.backend.begin(any(), anyString(), eq("Builder"))).thenReturn(url);
        f.sessions.requestLink(player, false);
        verify(player).sendMessage(argThat((Component message) ->
                message.children().stream().anyMatch(child ->
                        child instanceof TextComponent label
                                && label.content().equals("[Click here]")
                                && ClickEvent.openUrl(url).equals(child.clickEvent()))));
    }

    @Test
    void theSignInLinkIsRepeatedInChatEveryTwentySecondsUntilItExpires() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        String url = "https://school.example/auth/start?ticket=test";
        when(f.backend.begin(any(), anyString(), eq("Builder"))).thenReturn(url);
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
    void permanentlyAssignedAdministratorJoinsThroughTheExistingGameConnection() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        var direct = new VerifiedSession(PARTICIPANT, "Hill Name", Instant.MAX,
                org.thehill.hill175.access.ServerRole.ADMINISTRATOR, VerifiedSession.Origin.ADMIN_GRANT);
        when(f.backend.assignedAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), "Builder"))
                .thenReturn(java.util.Optional.of(direct));
        assertTrue(f.sessions.admitAssignedAdministrator(player));
        assertEquals(direct, f.sessions.session(player).orElseThrow());
        assertEquals(List.of(player), f.admitted);
        assertTrue(f.setup.isEmpty());
    }

    @Test
    void firstConnectionWaitsForPasswordSetupAndReturningConnectionOnlyNeedsPassword() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.confirm(player, "browser-code");
        assertTrue(f.sessions.session(player).isEmpty());
        assertTrue(f.admitted.isEmpty());
        f.worker.runNext();
        assertTrue(f.sessions.session(player).isEmpty());
        f.main.remove().run();
        assertEquals(List.of(player), f.setup);
        assertEquals(SsoPlayerSessions.Step.CREATE_PASSWORD, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.register(player);
        assertEquals(PARTICIPANT, f.sessions.session(player).orElseThrow().participantKey());
        assertEquals(List.of(player), f.admitted);
        f.sessions.disconnect(player);
        when(f.backend.hasPassword(anyString())).thenReturn(true);
        f.sessions.connect(player);
        assertEquals(SsoPlayerSessions.Step.LOGIN, f.sessions.step(player));
        assertTrue(f.sessions.session(player).isEmpty());
        f.login(player);
        assertTrue(f.sessions.session(player).orElseThrow().viaPassword());
        verify(f.backend, never()).begin(any(), anyString(), anyString());
    }

    @Test
    void administratorEntersWithoutEnrollmentAndQueuedVerificationCannotReplaceTheSession() {
        Fixture f = new Fixture();
        Player player = f.player("Visitor");
        f.sessions.connect(player);
        f.sessions.confirm(player, "pending-code");
        f.worker.runNext();
        VerifiedSession administrator = VerifiedSession.administrator(player.getUniqueId(), player.getName());
        when(f.backend.passwordAdministrator("java:" + player.getUniqueId(), player.getUniqueId(), player.getName()))
                .thenReturn(administrator);
        f.sessions.admitAdministrator(player);
        f.main.remove().run();
        assertEquals(administrator, f.sessions.session(player).orElseThrow());
        assertEquals(List.of(player), f.admitted);
        assertTrue(f.setup.isEmpty());
        f.sessions.disconnect(player);
        f.sessions.connect(player);
        assertTrue(f.sessions.session(player).isEmpty());
    }

    @Test
    void rejectsAConfirmationAfterDisconnectAndRejoinWithTheSameMinecraftUuid() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.confirm(player, "browser-code");
        f.worker.runNext();
        f.sessions.disconnect(player);
        f.sessions.connect(player);
        f.main.remove().run();
        assertTrue(f.sessions.session(player).isEmpty());
        assertTrue(f.admitted.isEmpty());
    }

    @Test
    void linkedJavaAndBedrockAccountsCannotPlayConcurrentlyAsTwoPeople() {
        Fixture f = new Fixture();
        Player java = f.player("JavaBuilder");
        Player bedrock = f.player(".BedrockBuilder");
        f.sessions.connect(java);
        f.sessions.connect(bedrock);
        f.confirm(java);
        f.register(java);
        f.confirm(bedrock);
        f.register(bedrock);
        assertTrue(f.sessions.session(java).isPresent());
        assertTrue(f.sessions.session(bedrock).isEmpty());
        f.sessions.disconnect(java);
        f.login(bedrock);
        assertEquals(PARTICIPANT, f.sessions.session(bedrock).orElseThrow().participantKey());
    }

    @Test
    void expiryRevokesAuthorizationImmediatelyAndThenClosesTheConnection() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.confirm(player);
        f.register(player);
        f.clock.now = f.clock.now.plusSeconds(1800);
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
    void authenticationDoesNotRevealPlayersToAnUnauthenticatedViewer() {
        Fixture f = new Fixture();
        Player verified = f.player("Builder");
        Player unverified = f.player("Visitor");
        f.sessions.connect(verified);
        f.sessions.connect(unverified);
        f.confirm(verified);
        f.register(verified);
        verify(unverified, never()).showPlayer(f.plugin, verified);
        verify(verified).setVisibleByDefault(false);
        assertFalse(f.sessions.session(unverified).isPresent());
    }

    @Test
    void closingTheControllerInvalidatesQueuedConfirmationCallbacks() {
        Fixture f = new Fixture();
        Player player = f.player("Builder");
        f.sessions.connect(player);
        f.sessions.confirm(player, "browser-code");
        f.worker.runNext();
        f.sessions.close();
        f.main.remove().run();
        assertTrue(f.admitted.isEmpty());
    }

    private static final class Fixture {
        private final JavaPlugin plugin = mock(JavaPlugin.class);
        private final MicrosoftSsoService backend = mock(MicrosoftSsoService.class);
        private final List<Player> online = new ArrayList<>();
        private final List<Player> admitted = new ArrayList<>();
        private final List<Player> setup = new ArrayList<>();
        private final ArrayDeque<Runnable> main = new ArrayDeque<>();
        private final ManualExecutor worker = new ManualExecutor();
        private final MutableClock clock = new MutableClock();
        private final SsoPlayerSessions sessions;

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
            when(backend.confirm(any(UUID.class), anyString())).thenAnswer(ignored ->
                    new VerifiedSession(PARTICIPANT, "Student Name", clock.now.plusSeconds(1800)));
            when(backend.savePassword(anyString(), any(VerifiedSession.class), any(char[].class), eq(false)))
                    .thenAnswer(invocation -> invocation.getArgument(1));
            when(backend.login(anyString(), any(char[].class))).thenAnswer(ignored ->
                    VerifiedSession.passwordLogin(PARTICIPANT, "Student Name", clock.now.plusSeconds(1800)));
            sessions = new SsoPlayerSessions(plugin, backend, player -> "java:" + player.getUniqueId(),
                    (player, identity) -> admitted.add(player), worker, clock, setup::add);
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

        private void confirm(Player player) {
            sessions.confirm(player, "browser-code");
            worker.runNext();
            main.remove().run();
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
