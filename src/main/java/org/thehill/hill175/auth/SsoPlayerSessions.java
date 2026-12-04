package org.thehill.hill175.auth;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.thehill.hill175.auth.sso.MicrosoftSsoService;
import org.thehill.hill175.auth.sso.SsoException;
import org.thehill.hill175.auth.sso.VerifiedSession;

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
    public enum Step { VERIFY_SCHOOL, CREATE_PASSWORD, LOGIN }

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
            connections.put(player.getUniqueId(), new Connection(gameIdentity, service.hasPassword(gameIdentity)));
            synchronizeViewer(player);
            updateSubject(player);
            return true;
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
        if (connection != null && !connection.enrolled) {
            try {
                if (service.hasPassword(connection.gameIdentity)) {
                    connection.enrolled = true;
                    connection.proof = null;
                    connection.awaitingCode = false;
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
        return connection.enrolled && !connection.awaitingCode ? Step.LOGIN : Step.VERIFY_SCHOOL;
    }

    public void openPasswordForm(Player player) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return;
        if (connection.enrolled) {
            service.cancel(connection.id);
            connection.awaitingCode = false;
            connection.resetPassword = false;
            connection.proof = null;
        }
        openSetup.accept(player);
    }

    public boolean isLinkOnlyPreview() { return Boolean.getBoolean("hill175.preview.linkOnly"); }

    public boolean admitAssignedAdministrator(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null) return false;
        try {
            var grant = service.assignedAdministrator(connection.gameIdentity, player.getUniqueId(), player.getName());
            if (grant.isEmpty()) return false;
            admit(player, connection, grant.get());
            return session(player).isPresent();
        } catch (SsoException denied) {
            player.kick(Component.text(denied.getMessage()));
            return true;
        }
    }

    public void admitAdministrator(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null || session(player).isPresent()) return;
        admit(player, connection, service.passwordAdministrator(connection.gameIdentity, player.getUniqueId(), player.getName()));
    }

    private void showLink(Player player, Connection connection, String url, String heading) {
        connection.linkUrl = url;
        connection.linkExpiresAt = clock.instant().plus(LINK_LIFETIME);
        sendLink(player, connection, heading);
    }

    public Optional<String> bedrockSignInLink(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (connection == null || !connection.gameIdentity.startsWith("bedrock:") || !connection.awaitingCode
                || connection.linkUrl == null || !clock.instant().isBefore(connection.linkExpiresAt)) return Optional.empty();
        return Optional.of(connection.linkUrl);
    }

    private void sendLink(Player player, Connection connection, String heading) {
        player.sendMessage(Component.empty());
        if (connection.gameIdentity.startsWith("bedrock:")) {
            player.sendMessage(Component.text(heading + (connection.awaitingCode
                    ? " Copy your link from the sign-in form. Type /hillmenu to reopen it."
                    : " Open this link in your browser:"), NamedTextColor.GOLD));
            player.sendMessage(Component.text(connection.linkUrl, NamedTextColor.AQUA)
                    .clickEvent(ClickEvent.openUrl(connection.linkUrl)));
        } else {
            player.sendMessage(Component.text(heading + " ", NamedTextColor.GOLD)
                    .append(Component.text("[Click here]", NamedTextColor.AQUA, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                            .clickEvent(ClickEvent.openUrl(connection.linkUrl))
                            .hoverEvent(HoverEvent.showText(Component.text("Open the Hill sign-in page in your browser")))));
        }
        connection.lastLinkShownAt = clock.instant();
    }

    /** Called every tick for players who are not signed in; repeats the current link every 20 seconds. */
    public void remindLink(Player player) {
        Connection connection = connections.get(player.getUniqueId());
        if (closed || connection == null || connection.linkUrl == null || connection.confirming || session(player).isPresent()) return;
        Instant now = clock.instant();
        if (now.isBefore(connection.lastLinkShownAt.plus(LINK_REMINDER_INTERVAL)) || step(player) != Step.VERIFY_SCHOOL) return;
        if (now.isBefore(connection.linkExpiresAt)) {
            sendLink(player, connection, "Sign in with your Hill Microsoft account:");
            return;
        }
        connection.lastLinkShownAt = now;
        boolean bedrock = connection.gameIdentity.startsWith("bedrock:");
        player.sendMessage(bedrock ? Component.text("Your sign-in link expired. Type /verify for a new one.", NamedTextColor.GOLD)
                : Component.text("Your sign-in link expired. ", NamedTextColor.GOLD)
                        .append(Component.text("[Click here for a new link]", NamedTextColor.AQUA, TextDecoration.BOLD, TextDecoration.UNDERLINED)
                                .clickEvent(ClickEvent.runCommand("/verify"))));
    }

    public void requestLink(Player player, boolean resetPassword) {
        if (session(player).isPresent()) {
            player.sendMessage(Component.text("Your Hill account is already verified for this connection.", NamedTextColor.YELLOW));
            return;
        }
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed) {
            return;
        }
        try {
            if (isLinkOnlyPreview()) {
                String url = service.previewAuthorizationLink(connection.id, connection.gameIdentity, player.getName());
                showLink(player, connection, url, "Microsoft sign-in preview:");
                return;
            }
            String url = service.begin(connection.id, connection.gameIdentity, player.getName());
            connection.awaitingCode = true;
            connection.resetPassword |= resetPassword && connection.enrolled;
            connection.proof = null;
            showLink(player, connection, url, connection.resetPassword
                    ? "Verify your Hill account to reset your server password:" : "Sign in with your Hill Microsoft account:");
            player.sendMessage(Component.text("[Enter Browser Code]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/hillmenu"))
                    .append(Component.text(" or type /verify <code> in Minecraft.", NamedTextColor.WHITE)));
            if (connection.enrolled) player.sendMessage(Component.text("[Back to password sign-in]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/login")));
            player.sendMessage(Component.text("Your school name will be visible to other verified participants. Never enter a code supplied by someone else.", NamedTextColor.GRAY));
            if (connection.gameIdentity.startsWith("bedrock:")) openSetup.accept(player);
        } catch (SsoException exception) {
            player.sendMessage(Component.text(exception.getMessage(), NamedTextColor.RED));
        }
    }

    public void confirm(Player player, String code) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) {
            return;
        }
        submit(player, connection, () -> service.confirm(connection.id, code), verified -> {
            if (!connection.enrolled || connection.resetPassword) {
                connection.proof = verified;
                player.sendMessage(Component.text("Hill account verified. Choose a server password to finish signing in. Next time, that’s all you’ll need.", NamedTextColor.GREEN));
                player.sendMessage(Component.text("If you close the form, reopen it with /hillmenu. Never use your Microsoft password.", NamedTextColor.GRAY));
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
            player.sendMessage(Component.text(connection.enrolled ? "This account already has a password. Use /login or /verify reset." : "Verify your Hill account with /verify before setting a server password.", NamedTextColor.YELLOW));
            return;
        }
        int minimum = Math.max(8, plugin.getConfig().getInt("authentication.password-min-length", 8));
        if (password == null || password.length() < minimum || password.length() > MAX_NEW_PASSWORD_LENGTH || password.codePoints().anyMatch(character ->
                Character.isWhitespace(character) || Character.isSpaceChar(character) || Character.isISOControl(character) || character == '§')) {
            player.sendMessage(Component.text("Choose a server password of " + minimum + "–" + MAX_NEW_PASSWORD_LENGTH + " characters with no spaces, control characters or §. Use /hillmenu to try again.", NamedTextColor.RED));
            return;
        }
        if (!password.equals(repeat)) {
            player.sendMessage(Component.text("The passwords didn’t match. Open /hillmenu and enter the same new password twice.", NamedTextColor.RED));
            return;
        }
        VerifiedSession proof = connection.proof;
        boolean replace = connection.resetPassword;
        submit(player, connection, () -> withPassword(password, secret -> service.savePassword(connection.gameIdentity, proof, secret, replace)), verified -> {
            connection.enrolled = true;
            admit(player, connection, verified);
        });
    }

    public void login(Player player, String password) {
        Connection connection = currentConnection(player);
        if (connection == null || connection.confirming || closed || session(player).isPresent()) return;
        if (!connection.enrolled) {
            player.sendMessage(Component.text(step(player) == Step.CREATE_PASSWORD ? "Open /hillmenu to set your server password first." : "First, verify your Hill account with /verify.", NamedTextColor.YELLOW));
            return;
        }
        if (password == null || password.isEmpty() || password.length() > 128) {
            player.sendMessage(Component.text("Enter your server password using /hillmenu or /login <password>.", NamedTextColor.RED));
            return;
        }
        submit(player, connection, () -> withPassword(password, secret -> service.login(connection.gameIdentity, secret)), verified -> admit(player, connection, verified));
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
                                player.sendMessage(Component.text(error == null ? "Sign-in expired. Reopen /hillmenu to try again." : error, NamedTextColor.RED));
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
            player.sendMessage(Component.text("Verification is busy. Try again shortly.", NamedTextColor.YELLOW));
        }
    }

    private void admit(Player player, Connection connection, VerifiedSession verified) {
        service.cancel(connection.id);
        connection.proof = null;
        connection.awaitingCode = false;
        connection.resetPassword = false;
        UUID existing = activeParticipants.get(verified.participantKey());
        if (existing != null && !existing.equals(player.getUniqueId())) {
            player.sendMessage(Component.text("This Hill account is already playing on another connection. Disconnect it, then sign in here.", NamedTextColor.RED));
            return;
        }
        activeParticipants.put(verified.participantKey(), player.getUniqueId());
        sessions.put(player.getUniqueId(), verified);
        try {
            onAuthenticated.accept(player, verified);
            synchronizeViewer(player);
            updateSubject(player);
        } catch (RuntimeException exception) {
            disconnect(player);
            plugin.getLogger().warning("A verified player could not enter safely; the connection was closed.");
            player.kick(Component.text("Hill 175 could not complete your admission. Please reconnect."));
        }
    }

    public void expireSessions(Consumer<Player> beforeClosing) {
        nameplates.tick();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (sessions.containsKey(player.getUniqueId()) && session(player).isEmpty()) {
                // Save gameplay state before either kick or the next authentication-lock teleport.
                try {
                    beforeClosing.accept(player);
                } catch (RuntimeException exception) {
                    plugin.getLogger().severe("Could not save gameplay state before an expired school session was closed.");
                }
                disconnect(player);
                player.kick(Component.text("Your Hill verification expired. Reconnect and sign in again."));
            }
        }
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
            service.cancel(connection.id);
        }
        connections.clear();
        sessions.clear();
        activeParticipants.clear();
        viewerBoards.clear();
    }

    /** Sign-in challenges last five minutes; stop offering a link a minute before it expires. */
    private static final Duration LINK_LIFETIME = Duration.ofMinutes(4);
    /** Repeat the link in chat this often, so it never fades or scrolls out of reach while a player signs in. */
    private static final Duration LINK_REMINDER_INTERVAL = Duration.ofSeconds(20);

    private static final class Connection {
        private final UUID id = UUID.randomUUID();
        private final String gameIdentity;
        private Component displayName;
        private boolean enrolled;
        private boolean awaitingCode;
        private boolean resetPassword;
        private boolean confirming;
        private VerifiedSession proof;
        private String linkUrl;
        private Instant linkExpiresAt;
        private Instant lastLinkShownAt;

        private Connection(String gameIdentity, boolean enrolled) {
            this.gameIdentity = gameIdentity;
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
