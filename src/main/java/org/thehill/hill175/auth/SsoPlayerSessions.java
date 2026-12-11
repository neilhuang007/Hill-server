package org.thehill.hill175.auth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.thehill.hill175.auth.sso.MicrosoftSsoService;
import org.thehill.hill175.auth.sso.MicrosoftSsoService.SignInLink;
import org.thehill.hill175.auth.sso.SsoException;
import org.thehill.hill175.auth.sso.VerifiedSession;
import org.thehill.hill175.ui.InstructionText;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bukkit boundary. All player mutations and connection bookkeeping run on the server thread. */
public final class SsoPlayerSessions implements AutoCloseable {
    public static final int MAX_NEW_PASSWORD_LENGTH = 122;
    /** A sign-in link with less than this left is replaced rather than shown again. */
    private static final Duration LINK_REUSE_MARGIN = Duration.ofSeconds(60);
    private static final Duration LINK_REMINDER_INTERVAL = Duration.ofSeconds(20);
    private static final Duration LEASE_RENEW_MARGIN = Duration.ofMinutes(5);
    private static final long REOPEN_TICKS = 5L;
    private static final int MAX_LINK_RETRIES = 3;
    private static final String BEDROCK_PREFIX = "bedrock:";
    private static final String BEDROCK_QR_HINT = "You can also scan the QR code in the sign in window, or on the map in your hand.";
    public enum Step { VERIFY_SCHOOL, CREATE_PASSWORD, LOGIN, ADMIN_UNLOCK }

    /**
     * What the sign-in popup shows right now. The url is set only while verifying a school account,
     * linkOnlyPreview stops at Microsoft, and notice is an optional one-time message.
     */
    public record Prompt(Step step, String url, boolean linkOnlyPreview, boolean resetting, String notice, boolean administrator) { }

    private final JavaPlugin plugin;
    private final SchoolNameplates nameplates;
    private final Consumer<Player> openSetup;
    private final MicrosoftSsoService service;
    private final Function<Player, String> identityResolver;
    private final BiConsumer<Player, VerifiedSession> onAuthenticated;
    private final ExecutorService confirmations;
    private final Clock clock;
    private final List<String> npcNames;
    private final Map<UUID, Connection> connections = new HashMap<>();
    private final Map<UUID, VerifiedSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, UUID> activeParticipants = new HashMap<>();
    private final Map<UUID, ViewerBoard> viewerBoards = new HashMap<>();
    private volatile boolean closed;

    public SsoPlayerSessions(JavaPlugin plugin, MicrosoftSsoService service,
                             BiConsumer<Player, VerifiedSession> onAuthenticated, Consumer<Player> openSetup) {
        this(plugin, service, new GameIdentityResolver(plugin)::resolve, onAuthenticated,
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128),
                        Thread.ofPlatform().daemon().name("hill175-confirm-", 0).factory()), Clock.systemUTC(), openSetup);
    }

    SsoPlayerSessions(JavaPlugin plugin, MicrosoftSsoService service, Function<Player, String> identityResolver,
                      BiConsumer<Player, VerifiedSession> onAuthenticated, ExecutorService confirmations, Clock clock,
                      Consumer<Player> openSetup) {
        this.plugin = plugin;
        this.nameplates = new SchoolNameplates(plugin, this::verifiedNameplate);
        this.openSetup = openSetup;
        this.service = service;
        this.identityResolver = identityResolver;
        this.onAuthenticated = onAuthenticated;
        this.confirmations = confirmations;
        this.clock = clock;
        this.npcNames = List.of("journey", "place", "people", "survival").stream()
                .map(category -> plugin.getConfig().getString("worlds.hub-npcs." + category + ".profile-name", ""))
                .filter(name -> !name.isBlank()).toList();
    }

    public boolean connect(Player player) {
        removeConnection(player);
        // New viewers cannot receive an existing student's player-info/name packets before their join event.
        player.setVisibleByDefault(false);
        player.displayName(Component.text(player.getName()));
        player.playerListName(null);
        try {
            String gameIdentity = identityResolver.apply(player);
            Connection connection = new Connection(gameIdentity, service.hasPassword(gameIdentity),
                    !plugin.getServer().getOnlineMode() && plugin.getConfig().getBoolean("authentication.offline-java-passwords"));
            service.assignedGameAdministrator(gameIdentity, player.getUniqueId(), player.getName())
                    .or(() -> service.assignedAdministrator(gameIdentity, player.getUniqueId(), player.getName()))
                    .ifPresent(administrator -> prepareAdministrator(connection, administrator, !connection.passwordRequired));
            connection.popup = new SignInPopupTimer(plugin, connection.bedrock, () -> wantsPopup(player, connection),
                    () -> openSetup.accept(player));
            connections.put(player.getUniqueId(), connection);
            connection.popup.start();
            synchronizeViewer(player);
            updateSubject(player);
            return true;
        } catch (SsoException denied) {
            updateSubject(player);
            player.kick(Component.text(denied.getMessage()));
            return false;
        } catch (RuntimeException exception) {
            updateSubject(player);
            plugin.getLogger().warning("Rejected a connection because its authenticated game identity was unavailable.");
            player.kick(Component.text("Your Minecraft identity could not be verified. Please contact Hill IT."));
            return false;
        }
    }

    public void disconnect(Player player) {
        removeConnection(player);
        updateSubject(player);
        if (player.isOnline()) {
            // Clear the departing/expired viewer's private real-name packets as well.
            synchronizeViewer(player);
            viewerBoards.remove(player.getUniqueId());
        }
    }

    private void removeConnection(Player player) {
        nameplates.removePlayer(player);
        Connection connection = connections.remove(player.getUniqueId());
        if (connection != null) {
            connection.popup.cancel();
            service.cancel(connection.id);
        }
        VerifiedSession old = sessions.remove(player.getUniqueId());
        if (old != null) {
            activeParticipants.remove(old.participantKey(), player.getUniqueId());
        }
        viewerBoards.remove(player.getUniqueId());
    }

    /** Safe for the asynchronous chat listener; expires even before the next server tick. */
    public Optional<VerifiedSession> session(Player player) {
        VerifiedSession session = sessions.get(player.getUniqueId());
        return session != null && session.expiresAt().isAfter(clock.instant()) ? Optional.of(session) : Optional.empty();
    }

    public Optional<String> nameLookup(String participantKey) {
        return service.nameLookup(participantKey);
    }

    private Connection currentConnection(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection != null && connection.proof != null && !connection.proof.expiresAt().isAfter(clock.instant())) {
            service.cancel(connection.id);
            connection.proof = null;
            connection.resetPassword = false;
        }
        if (connection != null && !connection.enrolled) {
            try {
                if (connection.administrator == null ? service.hasPassword(connection.gameIdentity)
                        : service.hasAdministratorPassword(connection.gameIdentity, connection.administrator)) {
                    connection.enrolled = true;
                    connection.proof = null;
                    connection.link = null;
                    connection.awaitingBrowser = false;
                    connection.resetPassword = false;
                }
            } catch (SsoException unavailable) {
                // A storage failure never upgrades a connection to password sign-in.
            }
        }
        return connection;
    }

    public Step step(Player player) {
        Connection connection = currentConnection(player);
        if (connection == null) return Step.VERIFY_SCHOOL;
        if (connection.proof != null && connection.proof.expiresAt().isAfter(clock.instant())) return Step.CREATE_PASSWORD;
        if (connection.administrator != null && !connection.enrolled && !connection.awaitingBrowser) return Step.ADMIN_UNLOCK;
        return connection.enrolled && !connection.awaitingBrowser ? Step.LOGIN : Step.VERIFY_SCHOOL;
    }

    public boolean administratorSignIn(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        return connection != null && connection.administrator != null;
    }

    public void openPasswordForm(Player player) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return;
        if (connection.enrolled) {
            service.cancel(connection.id);
            connection.link = null;
            connection.awaitingBrowser = false;
            connection.resetPassword = false;
            connection.proof = null;
        }
        openSetup.accept(player);
    }

    public boolean isLinkOnlyPreview() { return Boolean.getBoolean("hill175.preview.linkOnly"); }

    public boolean isBedrockConnection(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        return connection != null && connection.bedrock;
    }

    /** The client finished loading its world, so the first sign-in popup can open (a little later for Bedrock). */
    public void clientLoaded(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection != null && !closed) connection.popup.clientLoaded();
    }

    /** Join time chat fallback. The popup itself waits until the client has loaded. */
    public void announce(Player player) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent() || step(player) != Step.VERIFY_SCHOOL) return;
        SignInLink link = ensureLink(player, connection, false);
        if (link != null) sendLinkMessages(player, connection, link);
    }

    /**
     * The popup content for the player's current step. Empty when no link can be shown yet, in which case
     * a retry is already scheduled. Reuses the connection's current link and consumes the one-time notice.
     */
    public Optional<Prompt> prompt(Player player) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return Optional.empty();
        Step step = step(player);
        String url = null;
        if (step == Step.VERIFY_SCHOOL) {
            SignInLink link = ensureLink(player, connection, false);
            if (link == null) return Optional.empty();
            url = link.url();
        }
        String notice = connection.notice;
        connection.notice = null;
        return Optional.of(new Prompt(step, url, isLinkOnlyPreview(), connection.choosingPassword(), notice, connection.administrator != null));
    }

    public void admitAdministrator(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null || session(player).isPresent()) return;
        if (connection.confirming) throw new SsoException("A sign in request is in progress. Try /admin again in a moment.");
        VerifiedSession administrator = connection.administrator;
        // A shared key may create a game password, but cannot claim a linked school identity by an offline Java name.
        if (administrator == null || (connection.passwordRequired && !connection.enrolled && !administrator.participantKey().startsWith("game:"))) {
            administrator = connection.passwordRequired && !service.hasPassword(connection.gameIdentity)
                    ? service.offlinePasswordAdministrator(connection.gameIdentity, player.getUniqueId(), player.getName())
                    : service.passwordAdministrator(connection.gameIdentity, player.getUniqueId(), player.getName());
        }
        prepareAdministrator(connection, administrator, true);
        connection.popup.reopen(1L);
    }

    private void prepareAdministrator(Connection connection, VerifiedSession administrator, boolean maySetPassword) {
        service.cancel(connection.id);
        connection.administrator = administrator;
        connection.enrolled = service.hasAdministratorPassword(connection.gameIdentity, administrator);
        connection.proof = !connection.enrolled && maySetPassword
                ? service.beginAdministratorSetup(connection.id, connection.gameIdentity, administrator) : null;
        connection.link = null;
        connection.awaitingBrowser = false;
        connection.resetPassword = false;
        connection.notice = connection.proof != null ? "Choose your personal server password to finish administrator setup." : null;
    }

    /**
     * Shows the sign-in link again. The current link is reused, and a new one is requested only after a
     * password reset, when the old link is nearly out of time or when the service has dropped it.
     */
    public void requestLink(Player player, boolean resetPassword) {
        if (session(player).isPresent()) {
            player.sendMessage(Component.text("Your Hill account is already verified for this connection.", NamedTextColor.YELLOW));
            return;
        }
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed) {
            return;
        }
        if (connection.administrator != null && (!resetPassword || connection.administrator.participantKey().startsWith("game:"))) {
            if (resetPassword) player.sendMessage(Component.text("Contact the server operator to recover this administrator login.", NamedTextColor.YELLOW));
            openSetup.accept(player);
            return;
        }
        if (!resetPassword && connection.passwordRequired && connection.enrolled) {
            player.sendMessage(InstructionText.text("Enter your server password. If you forgot it, use /verify reset.", NamedTextColor.YELLOW));
            openPasswordForm(player);
            return;
        }
        if (!resetPassword && step(player) == Step.CREATE_PASSWORD) {
            openSetup.accept(player);
            return;
        }
        connection.awaitingBrowser = true;
        if (resetPassword) {
            service.cancel(connection.id);
            connection.link = null;
            connection.resetPassword = true;
            connection.proof = null;
        } else if (connection.link != null && !connection.linkPreview && service.discardOpenedLink(connection.id)) {
            connection.link = null;
        }
        SignInLink link = ensureLink(player, connection, resetPassword);
        if (link == null) return;
        sendLinkMessages(player, connection, link);
        openSetup.accept(player);
    }

    private boolean wantsPopup(Player player, Connection connection) {
        return !closed && player.isOnline() && connections.get(player.getUniqueId()) == connection
                && session(player).isEmpty();
    }

    /** Returns the connection's usable link, requesting a new one when needed. Null means none is available yet. */
    private SignInLink ensureLink(Player player, Connection connection, boolean fresh) {
        SignInLink existing = connection.link;
        if (!fresh && existing != null && linkUsable(connection, existing)) return existing;
        connection.link = null;
        Duration wait = service.linkCooldown(connection.gameIdentity);
        if (wait != null && wait.isPositive()) {
            scheduleLinkRetry(player, connection, wait);
            return null;
        }
        try {
            boolean preview = isLinkOnlyPreview();
            SignInLink link = preview
                    ? service.previewLink(connection.id, connection.gameIdentity, player.getName())
                    : service.beginLink(connection.id, connection.gameIdentity, player.getName());
            if (link == null) return null;
            connection.link = link;
            connection.linkPreview = preview;
            connection.linkRetries = 0;
            if (!preview) {
                connection.awaitingBrowser = true;
                connection.proof = null;
            }
            return link;
        } catch (SsoException exception) {
            player.sendMessage(InstructionText.text(exception.getMessage(), NamedTextColor.RED));
            return null;
        }
    }

    private boolean linkUsable(Connection connection, SignInLink link) {
        if (!connection.linkPreview && service.browserVerified(connection.id)) return true;
        if (!link.expiresAt().minus(LINK_REUSE_MARGIN).isAfter(clock.instant())) return false;
        // A preview link is never tracked by the service; a real one must still have its challenge.
        return connection.linkPreview || service.hasPendingLink(connection.id);
    }

    /** A rapid reconnect can hit the ten second link limit. Wait it out instead of leaving the player without a link. */
    private void scheduleLinkRetry(Player player, Connection connection, Duration wait) {
        long seconds = Math.max(1L, (wait.toMillis() + 999L) / 1000L);
        player.sendMessage(InstructionText.text("Your sign in link will be ready in about " + seconds + " seconds.", NamedTextColor.GRAY));
        if (connection.retryScheduled || connection.linkRetries >= MAX_LINK_RETRIES) return;
        connection.retryScheduled = true;
        connection.linkRetries++;
        long ticks = wait.toMillis() / 50L + 10L;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> retryLink(player, connection), ticks);
    }

    private void retryLink(Player player, Connection connection) {
        connection.retryScheduled = false;
        if (connection.confirming || !wantsPopup(player, connection) || step(player) != Step.VERIFY_SCHOOL) return;
        SignInLink link = ensureLink(player, connection, false);
        if (link == null) return;
        sendLinkMessages(player, connection, link);
        connection.popup.reopen(1L);
    }

    /** Called every tick for players who are not signed in; repeats the current link every 20 seconds. */
    public void remindLink(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null || connection.link == null || connection.lastLinkShownAt == null || connection.confirming || session(player).isPresent()) return;
        Instant now = clock.instant();
        if (now.isBefore(connection.lastLinkShownAt.plus(LINK_REMINDER_INTERVAL)) || step(player) != Step.VERIFY_SCHOOL) return;
        if (now.isBefore(connection.link.expiresAt().minus(LINK_REUSE_MARGIN))) {
            // Bedrock keeps the link in the popup and on the held QR map; repeated chat would cover the map.
            if (!connection.bedrock) sendLinkMessages(player, connection, connection.link);
            return;
        }
        connection.lastLinkShownAt = now;
        boolean bedrock = connection.gameIdentity.startsWith("bedrock:");
        player.sendMessage(bedrock ? InstructionText.text("Your sign-in link expired. Type /verify for a new one.", NamedTextColor.GOLD)
                : Component.text("Your sign-in link expired. ", NamedTextColor.GOLD)
                        .append(Component.text("[Click here for a new link]", NamedTextColor.AQUA, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                                .clickEvent(ClickEvent.runCommand("/verify"))));
    }

    /** Bedrock chat shows the URL as plain text; Java can open it directly. */
    private void sendLinkMessages(Player player, Connection connection, SignInLink link) {
        connection.lastLinkShownAt = clock.instant();
        String url = link.url();
        boolean bedrock = connection.bedrock;
        if (connection.linkPreview) {
            player.sendMessage(Component.text(bedrock ? "Open this Microsoft link in your browser: " : "Link preview: ", NamedTextColor.GOLD)
                    .append(Component.text(bedrock ? url : "[Open Microsoft sign-in]", NamedTextColor.AQUA)
                            .decorate(TextDecoration.UNDERLINED).clickEvent(ClickEvent.openUrl(url))));
            if (bedrock) {
                player.sendMessage(Component.text(BEDROCK_QR_HINT, NamedTextColor.WHITE));
                player.sendMessage(InstructionText.text("Type /verify to show the sign in form.", NamedTextColor.WHITE));
            }
            return;
        }
        String lead = connection.choosingPassword() ? "Verify your Hill account to set a server password: " : "Sign in with your Hill Microsoft account: ";
        player.sendMessage(Component.text(lead, NamedTextColor.GOLD)
                .append(Component.text(bedrock ? url : "[Sign in with Microsoft]", NamedTextColor.AQUA)
                        .decorate(TextDecoration.UNDERLINED).clickEvent(ClickEvent.openUrl(url))));
        player.sendMessage(Component.text(connection.choosingPassword() ? "Stay connected. Return to Minecraft after sign-in to choose your server password."
                : "Stay connected. This game will sign in automatically when you finish in your browser.", NamedTextColor.WHITE));
        if (bedrock) player.sendMessage(Component.text(BEDROCK_QR_HINT, NamedTextColor.WHITE));
        if (connection.enrolled) {
            player.sendMessage(bedrock ? InstructionText.text("To go back to password sign in, type /login.", NamedTextColor.WHITE)
                    : Component.text("[Back to password sign-in]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/login")));
        }
        player.sendMessage(Component.text("Only open your own sign-in link. Never share it. Your school name will be visible to other verified participants.", NamedTextColor.GRAY));
    }

    private void fail(Player player, Connection connection, String message) {
        player.sendMessage(InstructionText.text(message, NamedTextColor.RED));
        connection.notice = message;
        connection.popup.reopen(REOPEN_TICKS);
    }

    private void finishBrowserIfReady(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null || !connection.awaitingBrowser || connection.confirming || connection.linkPreview
                || connection.link == null || !service.browserVerified(connection.id)) return;
        submit(player, connection, () -> service.finishBrowserSignIn(connection.id), verified -> {
            if (connection.administrator == null) {
                connection.administrator = service.assignedAdministrator(connection.gameIdentity, player.getUniqueId(), player.getName()).orElse(null);
            }
            if ((connection.passwordRequired || connection.administrator != null) && !connection.resetPassword && service.hasPassword(connection.gameIdentity)) {
                connection.enrolled = true;
                openPasswordForm(player);
                return;
            }
            if (connection.choosingPassword() || connection.administrator != null) {
                connection.proof = verified;
                connection.link = null;
                connection.awaitingBrowser = false;
                connection.notice = "Hill account verified. Choose a server password.";
                player.sendMessage(InstructionText.text(connection.notice, NamedTextColor.GREEN));
                player.sendMessage(InstructionText.text("If you close the form, reopen it with /hillmenu. Never use your Microsoft password.", NamedTextColor.GRAY));
                openSetup.accept(player);
            } else {
                admit(player, connection, verified);
            }
        });
    }

    public void register(Player player, String password, String repeat) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return;
        if (step(player) != Step.CREATE_PASSWORD) {
            fail(player, connection, connection.enrolled
                    ? "This account already has a password. Use /login, or /verify reset if you forgot it."
                    : connection.administrator != null ? "Use /admin to start personal password setup."
                    : "Verify your Hill account first. Type /verify to show your sign in link.");
            return;
        }
        int minimum = Math.max(8, plugin.getConfig().getInt("authentication.password-min-length", 8));
        if (password == null || password.length() < minimum || password.length() > MAX_NEW_PASSWORD_LENGTH || password.codePoints().anyMatch(character ->
                Character.isWhitespace(character) || Character.isSpaceChar(character) || Character.isISOControl(character) || character == '§')) {
            fail(player, connection, "Choose a server password of " + minimum + " to " + MAX_NEW_PASSWORD_LENGTH + " characters with no spaces. Then try again.");
            return;
        }
        if (!password.equals(repeat)) {
            fail(player, connection, "The two passwords did not match. Enter the same new password twice.");
            return;
        }
        VerifiedSession proof = connection.proof;
        VerifiedSession administrator = connection.administrator;
        boolean replace = connection.enrolled && connection.resetPassword;
        submit(player, connection, () -> withPassword(password, secret -> service.savePassword(connection.gameIdentity, proof, secret, replace)), verified -> {
            connection.enrolled = true;
            connection.passwordAccepted = true;
            admit(player, connection, administrator == null ? verified.afterPasswordSetup() : administrator);
        });
    }

    public void login(Player player, String password) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return;
        if (!connection.enrolled) {
            fail(player, connection, step(player) == Step.CREATE_PASSWORD
                    ? "Set your server password first."
                    : connection.administrator != null ? "Use /admin to start personal password setup."
                    : "Verify your Hill account first. Type /verify to show your sign in link.");
            return;
        }
        if (password == null || password.isEmpty() || password.length() > 128) {
            fail(player, connection, "Enter your server password.");
            return;
        }
        VerifiedSession administrator = connection.administrator;
        submit(player, connection, () -> withPassword(password, secret -> administrator == null
                ? service.login(connection.gameIdentity, secret) : service.login(connection.gameIdentity, secret, administrator)), verified -> {
            connection.passwordAccepted = true;
            admit(player, connection, verified);
        });
    }

    private static VerifiedSession withPassword(String password, Function<char[], VerifiedSession> action) {
        char[] secret = password.toCharArray();
        try { return action.apply(secret); }
        finally { Arrays.fill(secret, '\0'); }
    }

    private void submit(Player player, Connection connection, Supplier<VerifiedSession> operation, Consumer<VerifiedSession> success) {
        connection.confirming = true;
        try {
            confirmations.execute(() -> {
                VerifiedSession result = null;
                String failure = null;
                try {
                    result = operation.get();
                } catch (SsoException exception) {
                    failure = exception.getMessage();
                } catch (RuntimeException exception) {
                    failure = "Sign-in is unavailable. Please contact Hill IT.";
                    plugin.getLogger().warning("A school verification could not be completed safely.");
                }
                VerifiedSession verified = result;
                String error = failure;
                if (!closed) {
                    try {
                        plugin.getServer().getScheduler().runTask(plugin, () -> {
                            if (closed || !player.isOnline() || connections.get(player.getUniqueId()) != connection
                                    || sessions.containsKey(player.getUniqueId())) return;
                            connection.confirming = false;
                            if (error != null || verified == null || !verified.expiresAt().isAfter(clock.instant())) {
                                fail(player, connection, error == null ? "Sign in expired. Try again." : error);
                                return;
                            }
                            success.accept(verified);
                        });
                    } catch (RuntimeException ignored) {
                        // Server/plugin shutdown invalidates the connection; never grant off-thread.
                    }
                }
            });
        } catch (RejectedExecutionException exception) {
            connection.confirming = false;
            fail(player, connection, "Verification is busy. Try again shortly.");
        }
    }

    private void admit(Player player, Connection connection, VerifiedSession verified) {
        if ((connection.passwordRequired || connection.administrator != null) && !connection.passwordAccepted) {
            fail(player, connection, "Enter your own server password to continue.");
            return;
        }
        service.cancel(connection.id);
        connection.proof = null;
        connection.link = null;
        connection.awaitingBrowser = false;
        connection.resetPassword = false;
        UUID existing = activeParticipants.get(verified.participantKey());
        if (existing != null && !existing.equals(player.getUniqueId())) {
            fail(player, connection, "This Hill account is already playing on another connection. Disconnect it, then sign in here.");
            return;
        }
        connection.popup.cancel();
        activeParticipants.put(verified.participantKey(), player.getUniqueId());
        sessions.put(player.getUniqueId(), verified);
        try {
            onAuthenticated.accept(player, verified);
            synchronizeViewer(player);
            updateSubject(player);
        } catch (RuntimeException exception) {
            disconnect(player);
            plugin.getLogger().warning("A verified player could not enter safely; the connection was closed.");
            player.kick(Component.text("Hill: Minecraft Edition could not complete your admission. Please reconnect."));
        }
    }

    /**
     * Renew connected player sessions while the identity is admitted. Elevated roles keep their verified expiry.
     */
    public void expireSessions(Consumer<Player> beforeClosing) {
        nameplates.tick();
        Instant now = clock.instant();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            VerifiedSession session = sessions.get(player.getUniqueId());
            if (session == null) {
                finishBrowserIfReady(player);
                continue;
            }
            if (renewLease(player, session, now)) continue;
            // Save gameplay state before either kick or the next authentication-lock teleport.
            try {
                beforeClosing.accept(player);
            } catch (RuntimeException exception) {
                plugin.getLogger().severe("Could not save gameplay state before a revoked school session was closed.");
            }
            disconnect(player);
            player.kick(Component.text("Your Hill verification ended. Reconnect and sign in again."));
        }
    }

    private boolean renewLease(Player player, VerifiedSession session, Instant now) {
        if (session.expiresAt().isAfter(now.plus(LEASE_RENEW_MARGIN))) return true;
        if (!session.renewablePlayer()) {
            return session.expiresAt().isAfter(now);
        }
        if (closed || connections.get(player.getUniqueId()) == null) return false;
        try {
            service.requireParticipantAdmission(session.participantKey());
        } catch (RuntimeException revoked) {
            return false;
        }
        sessions.replace(player.getUniqueId(), session, session.withExpiry(now.plus(MicrosoftSsoService.LEASE_LIFETIME)));
        return true;
    }

    public void displayRoleName(Player player, Component name) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || session(player).isEmpty()) return;
        connection.displayName = name;
    }

    private Component verifiedNameplate(Player player) {
        VerifiedSession identity = session(player).orElse(null);
        if (identity == null) return null;
        Component decorated = connections.get(player.getUniqueId()).displayName;
        return decorated == null ? Component.text(identity.displayName()) : decorated;
    }

    private void synchronizeViewer(Player viewer) {
        ViewerBoard board = viewerBoards.get(viewer.getUniqueId());
        if (board == null) {
            Scoreboard scoreboard = plugin.getServer().getScoreboardManager().getNewScoreboard();
            Team npcs = scoreboard.registerNewTeam("hill175_npcs");
            npcs.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
            npcs.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.NEVER);
            npcNames.forEach(npcs::addEntry);
            board = new ViewerBoard(scoreboard);
            viewerBoards.put(viewer.getUniqueId(), board);
            // A private scoreboard prevents real-name team packets from reaching unverified viewers.
            viewer.setScoreboard(scoreboard);
        }
        for (Player subject : plugin.getServer().getOnlinePlayers()) {
            updateSubjectForViewer(viewer, subject, board);
        }
    }

    /** Login/logout touches one subject on each viewer's retained board, rather than rebuilding N boards. */
    private void updateSubject(Player subject) {
        for (Player viewer : plugin.getServer().getOnlinePlayers()) {
            ViewerBoard board = viewerBoards.get(viewer.getUniqueId());
            if (board != null) {
                updateSubjectForViewer(viewer, subject, board);
            } else if (!subject.getUniqueId().equals(viewer.getUniqueId())) {
                viewer.hidePlayer(plugin, subject);
            }
        }
    }

    private void updateSubjectForViewer(Player viewer, Player subject, ViewerBoard board) {
        Optional<VerifiedSession> identity = session(subject);
        boolean visible = session(viewer).isPresent() && identity.isPresent();
        if (!subject.getUniqueId().equals(viewer.getUniqueId())) {
            if (visible) {
                viewer.showPlayer(plugin, subject);
            } else {
                viewer.hidePlayer(plugin, subject);
            }
        }
        if (visible) {
            Team team = board.subjectTeams.computeIfAbsent(subject.getUniqueId(),
                    ignored -> board.scoreboard.registerNewTeam("h175p" + board.nextTeam++));
            team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
            team.addEntry(subject.getName());
        } else {
            Team removed = board.subjectTeams.remove(subject.getUniqueId());
            if (removed != null) {
                removed.unregister();
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        nameplates.clear();
        confirmations.shutdownNow();
        for (Connection connection : connections.values()) {
            connection.popup.cancel();
            service.cancel(connection.id);
        }
        connections.clear();
        sessions.clear();
        activeParticipants.clear();
        viewerBoards.clear();
    }

    private static final class Connection {
        private final UUID id = UUID.randomUUID();
        private final String gameIdentity;
        private final boolean bedrock;
        private final boolean passwordRequired;
        private Component displayName;
        private boolean enrolled;
        private boolean passwordAccepted;
        private boolean awaitingBrowser;
        private boolean resetPassword;
        private boolean confirming;
        private VerifiedSession proof;
        private VerifiedSession administrator;
        /** The browser link this connection can still use, so reopening the popup does not request a new one. */
        private SignInLink link;
        private Instant lastLinkShownAt;
        private boolean linkPreview;
        private boolean retryScheduled;
        private int linkRetries;
        /** One-time message for the next popup. */
        private String notice;
        private SignInPopupTimer popup;

        private boolean choosingPassword() { return resetPassword || (passwordRequired && !enrolled); }

        private Connection(String gameIdentity, boolean enrolled, boolean javaPasswords) {
            this.gameIdentity = gameIdentity;
            this.bedrock = gameIdentity.startsWith(BEDROCK_PREFIX);
            this.passwordRequired = javaPasswords && !bedrock;
            this.enrolled = enrolled;
        }
    }

    private static final class ViewerBoard {
        private final Scoreboard scoreboard;
        private final Map<UUID, Team> subjectTeams = new HashMap<>();
        private int nextTeam;

        private ViewerBoard(Scoreboard scoreboard) {
            this.scoreboard = scoreboard;
        }
    }
}
