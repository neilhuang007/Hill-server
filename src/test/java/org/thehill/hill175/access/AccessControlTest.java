package org.thehill.hill175.access;

import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thehill.hill175.auth.sso.SsoException;
import org.thehill.hill175.auth.sso.VerifiedSession;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AccessControlTest {
    @TempDir Path directory;
    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");
    private static final String SCHOOL = "entra:76b02f9e-4050-43db-807c-e05e683be3de:8ef143d9-8b69-43b8-b1fb-5ddc68f8b4e4";
    private static final String TOKEN = "unit-test-bootstrap-credential-random-string-12345";
    private JavaPlugin plugin;
    private Server server;
    private ConsoleCommandSender console;

    @BeforeEach void setup() {
        plugin = mock(JavaPlugin.class);
        server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(server.getOnlinePlayers()).thenReturn(List.of());
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            call.getArgument(1, Runnable.class).run(); return mock(BukkitTask.class);
        });
        console = mock(ConsoleCommandSender.class);
    }
    private AccessControl access(boolean microsoft) throws Exception {
        return access(microsoft, player -> fail("Unexpected administrator login"));
    }
    private AccessControl access(boolean microsoft, Consumer<Player> admit) throws Exception {
        return new AccessControl(plugin, directory.resolve("moderation.json"), player -> true, admit, microsoft,
                Clock.fixed(NOW, ZoneOffset.UTC), AdminUnlockKey.hash(TOKEN), AccessStore.Profile::displayName);
    }
    private Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        when(player.addAttachment(plugin)).thenReturn(mock(PermissionAttachment.class));
        return player;
    }
    private void command(AccessControl access, org.bukkit.command.CommandSender sender, String... args) {
        access.onCommand(sender, mock(Command.class), "hillstaff", args);
    }
    private PlayerCommandPreprocessEvent event(Player player, String command) {
        var event = mock(PlayerCommandPreprocessEvent.class);
        when(event.getPlayer()).thenReturn(player); when(event.getMessage()).thenReturn(command);
        return event;
    }

    @Test void onlyLocalAdministratorAssignmentsAllowDirectEntry() throws Exception {
        Player player = player("Builder");
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.remember(player.getUniqueId(), "Builder", "Hill Name", SCHOOL, ServerRole.ADMINISTRATOR);
        }
        try (var access = access(true)) {
            assertFalse(access.hasAdministratorGrant(SCHOOL));
            var direct = new VerifiedSession(SCHOOL, "Hill Name", Instant.MAX, ServerRole.ADMINISTRATOR,
                    VerifiedSession.Origin.ADMIN_GRANT);
            assertThrows(SecurityException.class, () -> access.authenticated(player, direct));
            command(access, console, "role", SCHOOL, "administrator");
        }
        try (var access = access(true)) {
            assertTrue(access.hasAdministratorGrant(SCHOOL));
            access.authenticated(player, new VerifiedSession(SCHOOL, "Hill Name", Instant.MAX,
                    ServerRole.ADMINISTRATOR, VerifiedSession.Origin.ADMIN_GRANT));
            assertTrue(access.mayReviewReplays(player));
            command(access, console, "role", SCHOOL, "player");
        }
        try (var access = access(true)) {
            assertFalse(access.hasAdministratorGrant(SCHOOL));
        }
    }

    @Test void administratorCanGiveAndRevokeStaffByNameAcrossRestarts() throws Exception {
        Player admin = player("Admin"), target = player("Builder");
        String adminSubject = "game:" + admin.getUniqueId();
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.change(adminSubject, "role", "ADMINISTRATOR", "console", NOW, Instant.MAX);
            store.remember(target.getUniqueId(), target.getName(), "Hill Builder", SCHOOL, ServerRole.PLAYER);
        }
        var direct = new VerifiedSession(adminSubject, admin.getName(), Instant.MAX, ServerRole.ADMINISTRATOR,
                VerifiedSession.Origin.ADMIN_GRANT);
        try (var access = access(true)) {
            access.authenticated(admin, direct);
            assertEquals(List.of("give"), access.onTabComplete(admin, null, "staff", new String[]{"gi"}));
            access.onCommand(admin, null, "staff", new String[]{"give", "Hill", "Builder"});
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertEquals(ServerRole.STAFF, store.account(SCHOOL).assigned());
        }
        try (var access = access(true)) {
            access.authenticated(admin, direct);
            access.authenticated(target, new VerifiedSession(SCHOOL, "Hill Builder", NOW.plusSeconds(600)));
            doReturn(List.of(target)).when(server).getOnlinePlayers();
            assertTrue(access.mayReviewReplays(target));
            access.onCommand(admin, null, "staff", new String[]{"revoke", "Builder"});
            verify(admin, timeout(5000)).sendMessage("Removed the local Staff grant from Builder.");
            assertFalse(access.mayReviewReplays(target));
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertEquals(ServerRole.PLAYER, store.account(SCHOOL).assigned());
        }
    }

    @Test void staffCommandsRequireAdministratorAndPreserveHigherLocalRoles() throws Exception {
        Player moderator = player("Mod");
        try (var access = access(true)) {
            access.authenticated(moderator, new VerifiedSession(SCHOOL, "Hill Mod", NOW.plusSeconds(600), ServerRole.MODERATOR));
            for (String action : List.of("give", "revoke")) {
                access.onCommand(moderator, null, "staff", new String[]{action, "Builder"});
                assertTrue(access.onTabComplete(moderator, null, "staff", new String[]{action, ""}).isEmpty());
            }
            verify(moderator, times(2)).sendMessage("This control requires the Administrator role.");
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.change(SCHOOL, "role", "MODERATOR", "console", NOW, Instant.MAX);
            assertThrows(SecurityException.class, () -> store.changeStaffGrant(SCHOOL, true, "console", NOW));
            assertThrows(SecurityException.class, () -> store.changeStaffGrant(SCHOOL, false, "console", NOW));
            assertEquals(ServerRole.MODERATOR, store.account(SCHOOL).assigned());
            store.change(SCHOOL, "role", "STAFF", "console", NOW, Instant.MAX);
            store.changeStaffGrant(SCHOOL, false, "console", NOW);
            assertEquals(ServerRole.MODERATOR, store.account(SCHOOL).microsoft());
        }
    }

    @Test void staffGetsRecoveryAndModeratorsGetModerationWithoutOperatorPrivileges() throws Exception {
        try (var access = access(true)) {
            Player staff = player("Staff");
            access.authenticated(staff, new VerifiedSession(SCHOOL, "Hill Staff", NOW.plusSeconds(1800), ServerRole.STAFF));
            PermissionAttachment attachment = staff.addAttachment(plugin);
            verify(attachment).setPermission("hill175.campus.rollback", true);
            verify(attachment).setPermission("hill175.replay", true);
            assertTrue(access.mayReviewReplays(staff));
            verify(attachment, never()).setPermission("hill175.moderation", true);
            verify(staff, never()).setOp(anyBoolean());
            Player moderator = player("Moderator");
            access.authenticated(moderator, new VerifiedSession(SCHOOL, "Hill Staff", NOW.plusSeconds(1800), ServerRole.MODERATOR));
            verify(moderator.addAttachment(plugin)).setPermission("hill175.moderation", true);
            verify(moderator, never()).setOp(anyBoolean());
        }
    }

    @Test void operatorStatusAndPermissionAloneDoNotGrantReplayAccess() throws Exception {
        Player student = player("StudentOperator");
        when(student.isOp()).thenReturn(true);
        when(student.hasPermission("hill175.replay")).thenReturn(true);
        try (var access = access(true)) {
            assertFalse(access.mayReviewReplays(student));
            access.authenticated(student, new VerifiedSession(SCHOOL, "Hill Student", NOW.plusSeconds(1800)));
            assertFalse(access.mayReviewReplays(student));
        }
    }

    @Test void playersCannotGrantRolesAndModeratorsCannotManagePeersOrPromoteThemselves() throws Exception {
        Player player = player("Player");
        try (var access = access(true)) {
            access.authenticated(player, new VerifiedSession(SCHOOL, "Hill Player", NOW.plusSeconds(1800)));
            command(access, player, "role", SCHOOL, "administrator");
            command(access, player, "ban", SCHOOL, "permanent", "Reason");
            verify(player).sendMessage("This control requires the Administrator role.");
            verify(player).sendMessage("This control requires the Moderator role.");
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.change(SCHOOL, "role", "MODERATOR", "console", NOW, Instant.MAX);
        }
        try (var access = access(true)) {
            access.authenticated(player, new VerifiedSession(SCHOOL, "Hill Player", NOW.plusSeconds(1800)));
            command(access, player, "ban", SCHOOL, "permanent", "Reason");
            verify(player).sendMessage("You can manage only lower roles. Use the server console to appoint or change administrators.");
            command(access, player, "role", SCHOOL, "administrator");
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertEquals(ServerRole.MODERATOR, store.account(SCHOOL).role());
            assertNull(store.account(SCHOOL).ban());
        }
    }

    @Test void microsoftBanRejectsBothKnownTransportsAndFreshAliasAdmission() throws Exception {
        Player java = player("JavaName"), bedrock = player(".BedrockName");
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.remember(java.getUniqueId(), java.getName(), "Hill Person", SCHOOL, ServerRole.PLAYER);
            store.remember(bedrock.getUniqueId(), bedrock.getName(), "Hill Person", SCHOOL, ServerRole.PLAYER);
        }
        try (var access = access(true)) {
            assertEquals(List.of(".BedrockName"), access.onTabComplete(console, null, "hillstaff", new String[]{"ban", ".Bed"}));
            command(access, console, "ban", "game:" + bedrock.getUniqueId(), "permanent", "Griefing");
        }
        try (var access = access(true)) {
            for (Player player : List.of(java, bedrock)) {
                var preLogin = mock(AsyncPlayerPreLoginEvent.class);
                UUID id = player.getUniqueId();
                when(preLogin.getUniqueId()).thenReturn(id);
                access.onPreLogin(preLogin);
                verify(preLogin).disallow(eq(AsyncPlayerPreLoginEvent.Result.KICK_BANNED), any(net.kyori.adventure.text.Component.class));
                assertFalse(access.allowed(player));
            }
            assertThrows(SsoException.class, () -> access.requireSchoolAdmission(SCHOOL));
            assertThrows(SecurityException.class, () -> access.authenticated(player("FreshAlias"), new VerifiedSession(SCHOOL, "New Name", NOW.plusSeconds(1800))));
        }
    }

    @Test void mutedAccountsCannotChatOrUsePrivateMessageOrNamespacedBypasses() throws Exception {
        Player java = player("JavaName"), bedrock = player(".BedrockName");
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.remember(java.getUniqueId(), java.getName(), "Hill Person", SCHOOL, ServerRole.PLAYER);
            store.remember(bedrock.getUniqueId(), bedrock.getName(), "Hill Person", SCHOOL, ServerRole.PLAYER);
            store.change(SCHOOL, "mute", "Chat abuse", "console", NOW, NOW.plusSeconds(600));
        }
        try (var access = access(true)) {
            for (Player player : List.of(java, bedrock)) {
                AsyncChatEvent chat = mock(AsyncChatEvent.class); when(chat.getPlayer()).thenReturn(player);
                access.onChat(chat); verify(chat).setCancelled(true);
                for (String text : List.of("/msg Other hi", "/minecraft:tell Other hi", "/me hello", "/team invite Other")) {
                    var command = event(player, text); access.onCommand(command); verify(command).setCancelled(true);
                }
                var campus = event(player, "/campus home"); access.onCommand(campus); verify(campus, never()).setCancelled(true);
            }
        }
    }

    @Test void consoleCanAssignAnOfflineAdministratorAndBanWithDurableAudit() throws Exception {
        try (var access = access(true)) {
            command(access, console, "role", SCHOOL, "administrator");
            command(access, console, "ban", SCHOOL, "7d", "Reason");
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertEquals(ServerRole.ADMINISTRATOR, store.account(SCHOOL).role());
            assertEquals(NOW.plusSeconds(7 * 86400), store.account(SCHOOL).ban().until());
        }
    }

    @Test void explicitTransportTargetsCannotBypassSchoolRoleHierarchy() throws Exception {
        Player moderator = player("Moderator"), administrator = player("Administrator");
        String mod = "entra:76b02f9e-4050-43db-807c-e05e683be3de:" + UUID.randomUUID();
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.remember(moderator.getUniqueId(), moderator.getName(), "Hill Moderator", mod, ServerRole.MODERATOR);
            store.remember(administrator.getUniqueId(), administrator.getName(), "Hill Administrator", SCHOOL, ServerRole.ADMINISTRATOR);
        }
        try (var access = access(true)) {
            access.authenticated(moderator, new VerifiedSession(mod, "Hill Moderator", NOW.plusSeconds(1800), ServerRole.MODERATOR));
            command(access, moderator, "ban", "game:" + administrator.getUniqueId(), "permanent", "Reason");
            verify(moderator).sendMessage("You can manage only lower roles. Use the server console to appoint or change administrators.");
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertNull(store.account("game:" + administrator.getUniqueId()).ban());
        }
    }

    @Test void missingTransportIdentityIsDeniedBeforeAWriteIsQueued() throws Exception {
        Player unsigned = player(".Unsigned");
        when(unsigned.getUniqueId()).thenReturn(new UUID(0, 0));
        try (var access = access(false)) {
            assertThrows(SecurityException.class, () -> access.authenticated(unsigned,
                    new VerifiedSession("unsigned", unsigned.getName(), NOW.plusSeconds(600))));
        }
        verify(server, never()).shutdown();
    }

    @Test void sharedPasswordSavesTwoIndependentGrantsThatSurviveRestart() throws Exception {
        Player first = player("First"), second = player(".Second");
        var admitted = new java.util.ArrayList<Player>();
        try (var access = access(true, admitted::add)) {
            for (Player player : List.of(first, second)) {
                var request = event(player, "/admin " + TOKEN);
                access.onCommand(request);
                verify(request).setCancelled(true);
                verify(request).setMessage("/admin");
                access.authenticated(player, VerifiedSession.administrator(player.getUniqueId(), player.getName()));
                verify(player.addAttachment(plugin)).setPermission("hill175.roles.manage", true);
                var quit = mock(org.bukkit.event.player.PlayerQuitEvent.class);
                when(quit.getPlayer()).thenReturn(player);
                access.onQuit(quit);
                assertFalse(access.mayReviewReplays(player));
            }
            assertEquals(List.of(first, second), admitted);
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            for (Player player : admitted) {
                String subject = "game:" + player.getUniqueId();
                assertEquals(ServerRole.ADMINISTRATOR, store.account(subject).assigned());
                assertEquals(ServerRole.PLAYER, store.account(subject).microsoft());
                assertEquals(subject, store.profile(player.getUniqueId()).orElseThrow().subject());
            }
        }
        try (var access = access(true)) {
            for (Player player : admitted) {
                access.authenticated(player, new VerifiedSession("game:" + player.getUniqueId(), player.getName(),
                        Instant.MAX, ServerRole.ADMINISTRATOR, VerifiedSession.Origin.ADMIN_GRANT));
                assertTrue(access.mayReviewReplays(player));
            }
        }
    }

    @Test void wrongPasswordsAreLimitedBeforeLoginAndBannedPlayersCannotUseThePassword() throws Exception {
        Player first = player("First"), banned = player("Banned");
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            store.change("game:" + banned.getUniqueId(), "ban", "Reason", "console", NOW, Instant.MAX);
        }
        try (var access = access(true)) {
            for (int i = 0; i < 5; i++) access.onCommand(event(first, "/admin wrong"));
            access.onCommand(event(first, "/admin " + TOKEN));
            verify(first).sendMessage("Too many administrator password attempts. Try again later.");
            access.adminPassword(banned, TOKEN);
            assertFalse(access.mayReviewReplays(first));
            assertFalse(access.mayReviewReplays(banned));
            assertFalse(access.hasAdministratorGrant("game:" + first.getUniqueId()));
            assertFalse(access.hasAdministratorGrant("game:" + banned.getUniqueId()));
        }
    }

    @Test void signedInPlayerCanElevateWithoutReplacingTheirSchoolAccount() throws Exception {
        Player player = player("Enrolled");
        try (var access = access(true)) {
            access.authenticated(player, VerifiedSession.passwordLogin(SCHOOL, "Student", NOW.plusSeconds(600)));
            access.onCommand(event(player, "/admin unlock " + TOKEN));
            verify(player.addAttachment(plugin)).setPermission("hill175.roles.manage", true);
        }
        try (var store = new AccessStore(directory.resolve("moderation.json"))) {
            assertEquals(ServerRole.ADMINISTRATOR, store.account(SCHOOL).assigned());
            assertEquals(ServerRole.PLAYER, store.account(SCHOOL).microsoft());
            assertEquals(ServerRole.PLAYER, store.account("game:" + player.getUniqueId()).assigned());
            assertEquals(SCHOOL, store.profile(player.getUniqueId()).orElseThrow().subject());
        }
    }
}
