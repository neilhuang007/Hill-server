package org.thehill.hill175.access;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.auth.sso.SsoException;
import org.thehill.hill175.auth.sso.VerifiedSession;
import org.thehill.hill175.compat.PaperRuntime;
import org.thehill.hill175.ui.InstructionText;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Canonical account moderation shared by Java, Bedrock, school admission, chat and recovery. */
public final class AccessControl implements Listener, CommandExecutor, TabCompleter, AutoCloseable {
    private static final Component ADMIN_BADGE = Component.text("[ADMIN] ", NamedTextColor.RED);
    private static final Component STAFF_BADGE = Component.text("[staff] ", NamedTextColor.AQUA);
    private BiConsumer<Player, Component> displayNameChanged = (player, name) -> { };

    public void displayNameChanged(BiConsumer<Player, Component> action) { displayNameChanged = action; }
    public static final int MAX_REASON_LENGTH = 240;
    private static final int MAX_SUGGESTIONS = 20;
    private static final List<String> DURATIONS = List.of("10m", "2h", "7d", "permanent");

    private record Session(String subject, ServerRole microsoft, Instant expiresAt, String gameName, String displayName,
                           boolean directEntry, boolean personalPassword) { }
    private enum StaffAction {
        HELP(ServerRole.PLAYER, ""), WHOAMI(ServerRole.PLAYER, ""), INFO(ServerRole.STAFF, "<target>"),
        BAN(ServerRole.MODERATOR, "<target> <10m|2h|7d|permanent> <reason>"), UNBAN(ServerRole.MODERATOR, "<target>"),
        MUTE(ServerRole.MODERATOR, "<target> <10m|2h|7d|permanent> <reason>"), UNMUTE(ServerRole.MODERATOR, "<target>"),
        GIVE(ServerRole.ADMINISTRATOR, "<target>"), REVOKE(ServerRole.ADMINISTRATOR, "<target>"),
        KICK(ServerRole.MODERATOR, "<target> <reason>"), ROLE(ServerRole.ADMINISTRATOR, "<target> <player|staff|moderator|administrator>");

        private final ServerRole minimum;
        private final String arguments;
        StaffAction(ServerRole minimum, String arguments) { this.minimum = minimum; this.arguments = arguments; }
        String verb() { return name().toLowerCase(Locale.ROOT); }
        boolean staffGrant() { return this == GIVE || this == REVOKE; }
        String usage() { return (staffGrant() ? "/staff " : "/hillstaff ") + verb() + (arguments.isEmpty() ? "" : " " + arguments); }
        boolean hasTarget() { return !arguments.isEmpty(); }
        boolean mutates() { return hasTarget() && this != INFO; }
        boolean timed() { return this == BAN || this == MUTE; }
        boolean validArity(int count) {
            return timed() ? count >= 4 : this == KICK ? count >= 3 : this == ROLE ? count == 3 : count == (hasTarget() ? 2 : 1);
        }
    }
    private static final Set<String> MUTED_COMMANDS = Set.of("admin", "hillmenu", "verify", "login", "register", "help", "rules",
            "campus", "campusbackup", "hill175", "h175", "competition", "hub", "lobby", "camera", "entry", "hillstaff", "staff",
            "download", "hillreplay", "party", "invite", "blueprint", "review");
    private final JavaPlugin plugin;
    private final AccessStore store;
    private final Predicate<Player> authenticated;
    private final Consumer<Player> admitAdministrator;
    private final boolean microsoft;
    private final Function<AccessStore.Profile, String> displayName;
    private final Clock clock;
    private final String unlockHash;
    private final Map<String, Attempts> unlockAttempts = new HashMap<>();
    private Instant globalUnlockReset = Instant.MIN;
    private int globalUnlockFailures;
    private final ThreadPoolExecutor writes = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), Thread.ofPlatform().daemon().name("hill175-moderation-", 0).factory());
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, PermissionAttachment> permissions = new HashMap<>();
    private volatile boolean closing;

    public AccessControl(JavaPlugin plugin, Path file, Predicate<Player> authenticated, Consumer<Player> admitAdministrator,
                         Function<String, Optional<String>> schoolNames) throws IOException {
        this(plugin, file, authenticated, admitAdministrator, schoolNames != null, Clock.systemUTC(), configuredHash(plugin, file),
                schoolNames == null ? AccessStore.Profile::gameName : profile -> schoolNames.apply(profile.subject()).orElse(""));
    }
    AccessControl(JavaPlugin plugin, Path file, Predicate<Player> authenticated, Consumer<Player> admitAdministrator, boolean microsoft, Clock clock, String unlockHash,
                          Function<AccessStore.Profile, String> displayName) throws IOException {
        this.admitAdministrator = admitAdministrator;
        this.displayName = displayName;
        this.plugin = plugin; this.authenticated = authenticated; this.microsoft = microsoft; this.clock = clock;
        this.unlockHash = unlockHash;
        store = new AccessStore(file);
    }
    private static String configuredHash(JavaPlugin plugin, Path file) throws IOException {
        PaperRuntime.requirePrivateCommands(plugin.getServer());
        return AdminUnlockKey.load(file.toAbsolutePath().getParent(), System.getenv("HILL175_ADMIN_UNLOCK_SHA256"));
    }

    /** Also called by SSO before any new game alias is linked. */
    public void requireSchoolAdmission(String subject) {
        AccessStore.Sanction ban = store.account(subject).ban();
        if (active(ban)) throw new SsoException("This Hill account is banned from this server. Reason: " + ban.reason());
    }

    public boolean hasAdministratorGrant(String subject) {
        return store.account(subject).assigned() == ServerRole.ADMINISTRATOR;
    }

    public boolean allowed(Player player) {
        try {
            Session session = sessions.get(player.getUniqueId());
            return (session == null || !session.directEntry || hasAdministratorGrant(session.subject))
                    && !active(ban(player.getUniqueId(), subject(player)));
        }
        catch (RuntimeException unavailable) { return false; }
    }

    /** Main thread admission, before gameplay unlocks. */
    public void authenticated(Player player, VerifiedSession identity) {
        UUID id = player.getUniqueId();
        if (id.getMostSignificantBits() == 0 && id.getLeastSignificantBits() == 0) {
            throw new SecurityException("Your Minecraft account could not be identified. Reconnect with your game account.");
        }
        boolean adminLogin = identity.origin() == VerifiedSession.Origin.ADMIN_PASSWORD;
        String subject = microsoft ? identity.participantKey() : gameSubject(id);
        AccessStore.Sanction ban = ban(player.getUniqueId(), subject);
        if (active(ban)) throw new SecurityException("You are banned from this server. Reason: " + ban.reason());
        String gameName = player.getName();
        if (adminLogin) saveAdministratorGrant(id, subject, gameName, identity.displayName());
        boolean directEntry = adminLogin || identity.origin() == VerifiedSession.Origin.ADMIN_GRANT;
        if (directEntry && !hasAdministratorGrant(subject)) throw new SecurityException("Your administrator grant has changed. Reconnect to sign in.");
        ServerRole verifiedRole = directEntry || identity.viaPassword() ? ServerRole.PLAYER : identity.role();
        sessions.put(id, new Session(subject, verifiedRole, identity.expiresAt(), gameName, identity.displayName(),
                directEntry, directEntry || identity.viaPassword() || identity.origin() == VerifiedSession.Origin.PASSWORD_SETUP));
        applyPermissions(player);
        if (adminLogin) return;
        submit(() -> store.remember(id, gameName, identity.displayName(), subject, directEntry || identity.viaPassword() ? null : identity.role()), () -> { });
    }

    private boolean active(AccessStore.Sanction sanction) { return sanction != null && sanction.active(clock.instant()); }
    private static String gameSubject(UUID id) { return "game:" + id; }
    private String subject(Player player) {
        return subject(player.getUniqueId());
    }
    private String subject(UUID id) {
        if (!microsoft) return gameSubject(id);
        Session session = sessions.get(id);
        return session != null ? session.subject : store.profile(id).map(AccessStore.Profile::subject).orElse(gameSubject(id));
    }
    private ServerRole role(Player player) {
        Session session = sessions.get(player.getUniqueId());
        return sessionActive(session) && authenticated.test(player) ? effectiveRole(session) : ServerRole.PLAYER;
    }
    private boolean sessionActive(Session session) {
        return session != null && session.expiresAt.isAfter(clock.instant());
    }
    private ServerRole effectiveRole(Session session) {
        ServerRole assigned = store.account(session.subject).assigned();
        if (microsoft && assigned == ServerRole.ADMINISTRATOR && !session.personalPassword) return session.microsoft;
        return higher(assigned, session.microsoft);
    }
    private static ServerRole higher(ServerRole first, ServerRole second) {
        return first.atLeast(second) ? first : second;
    }
    private AccessStore.Sanction ban(UUID id, String subject) {
        AccessStore.Sanction game = store.account(gameSubject(id)).ban();
        return active(game) ? game : store.account(subject).ban();
    }
    private boolean muted(Player player) {
        return active(store.account(subject(player)).mute()) || active(store.account(gameSubject(player.getUniqueId())).mute());
    }

    public boolean mayReviewReplays(Player player) {
        return authenticated.test(player) && role(player).atLeast(ServerRole.STAFF);
    }

    private void applyPermissions(Player player) {
        PermissionAttachment previous = permissions.remove(player.getUniqueId());
        if (previous != null) player.removeAttachment(previous);
        ServerRole role = role(player);
        Session session = sessions.get(player.getUniqueId());
        if (session != null && authenticated.test(player)) {
            Component name = switch (role) {
                case ADMINISTRATOR -> Component.empty().append(ADMIN_BADGE).append(Component.text(session.gameName()));
                case STAFF, MODERATOR -> Component.empty().append(STAFF_BADGE).append(Component.text(session.displayName()));
                case PLAYER -> Component.text(session.displayName());
            };
            displayNameChanged.accept(player, name);
        }
        if (role == ServerRole.PLAYER) return;
        PermissionAttachment attachment = player.addAttachment(plugin);
        attachment.setPermission("hill175.staff", true);
        attachment.setPermission("hill175.campus.rollback", true);
        attachment.setPermission("hill175.replay", true);
        attachment.setPermission("hill175.blueprint.review", true);
        if (role.atLeast(ServerRole.MODERATOR)) attachment.setPermission("hill175.moderation", true);
        if (role == ServerRole.ADMINISTRATOR) {
            attachment.setPermission("hill175.roles.manage", true);
            attachment.setPermission("hill175.blueprint.backup", true);
        }
        permissions.put(player.getUniqueId(), attachment);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        try {
            UUID id = event.getUniqueId();
            var ban = ban(id, subject(id));
            if (active(ban)) event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED,
                    Component.text("You are banned from this server. Reason: " + ban.reason()));
        } catch (RuntimeException unavailable) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Admission is unavailable. Contact server staff."));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        boolean blocked;
        try { blocked = !allowed(event.getPlayer()) || muted(event.getPlayer()); }
        catch (RuntimeException unavailable) { blocked = true; }
        if (blocked) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(Component.text("You are muted. Contact server staff if you need help."));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String[] words = event.getMessage().strip().split("\\s+", 2);
        if (words.length == 2 && words[0].equalsIgnoreCase("/admin")) {
            event.setCancelled(true);
            event.setMessage("/admin");
            String[] args = words[1].split("\\s+");
            adminPassword(event.getPlayer(), args.length == 2 && args[0].equals("unlock") ? args[1] : words[1]);
            return;
        }
        String command = event.getMessage().split("\\s+", 2)[0].replaceFirst("^/", "").toLowerCase(Locale.ROOT);
        boolean blocked;
        try { blocked = !allowed(event.getPlayer()) || (muted(event.getPlayer()) && !MUTED_COMMANDS.contains(command)); }
        catch (RuntimeException unavailable) { blocked = true; }
        if (blocked) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(Component.text("Messaging commands are unavailable while you are muted."));
        }
    }

    public boolean adminPassword(Player player, String password) {
        if (closing || !player.isOnline() || !allowed(player)) return false;
        Instant now = clock.instant();
        if (!globalUnlockReset.isAfter(now)) { globalUnlockFailures = 0; globalUnlockReset = now.plusSeconds(900); }
        String subject = subject(player);
        Attempts attempts = unlockAttempts.get(subject);
        if (globalUnlockFailures >= 20 || (attempts != null && attempts.until.isAfter(now) && attempts.failures >= 5)) {
            player.sendMessage("Too many administrator password attempts. Try again later."); return false;
        }
        if (!AdminUnlockKey.matches(password, unlockHash)) {
            if (attempts == null || !attempts.until.isAfter(now)) attempts = new Attempts(now.plusSeconds(900));
            attempts.failures++; unlockAttempts.put(subject, attempts); globalUnlockFailures++;
            // Keep failed guesses bounded even during large sign-in events.
            unlockAttempts.entrySet().removeIf(entry -> !entry.getValue().until.isAfter(now));
            player.sendMessage("Incorrect administrator password."); return false;
        }
        unlockAttempts.remove(subject);
        try {
            UUID id = player.getUniqueId();
            Session session = sessions.get(id);
            if (!sessionActive(session) || !authenticated.test(player)) {
                admitAdministrator.accept(player);
                return true;
            }
            saveAdministratorGrant(id, session.subject, session.gameName, session.displayName);
            if (microsoft && !session.personalPassword) {
                player.kick(Component.text("Administrator access saved. Rejoin to set or enter your personal server password."));
                return true;
            }
            applyPermissions(player);
            player.sendMessage("Administrator access saved for this account.");
            return true;
        } catch (SecurityException | SsoException denied) { player.sendMessage(denied.getMessage()); return false; }
    }
    private void saveAdministratorGrant(UUID id, String subject, String gameName, String displayName) {
        try {
            store.grantAdministratorLogin(id, new AccessStore.Profile(subject, gameName, displayName), clock.instant());
        } catch (IOException failure) {
            plugin.getLogger().severe("The permanent administrator grant could not be saved.");
            throw new SecurityException("Administrator access could not be saved. Contact the server operator.", failure);
        }
    }

    private static final class Attempts {
        private final Instant until;
        private int failures;
        private Attempts(Instant until) { this.until = until; }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        sessions.remove(event.getPlayer().getUniqueId());
        var attachment = permissions.remove(event.getPlayer().getUniqueId());
        if (attachment != null) event.getPlayer().removeAttachment(attachment);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            ServerRole actorRole = senderRole(sender);
            StaffAction action = args.length == 0 ? StaffAction.HELP : staffAction(args[0]);
            if (!actorRole.atLeast(action.minimum)) {
                throw new SecurityException("This control requires the " + action.minimum.label() + " role.");
            }
            if (action.hasTarget()) args = nameArguments(action, args);
            if (args.length > 0 && (!action.validArity(args.length) || (action.hasTarget() && args[1].isBlank()))) {
                throw new IllegalArgumentException("Usage: " + usage(action, sender));
            }
            if (action == StaffAction.HELP) {
                sender.sendMessage("Hill staff controls:");
                for (StaffAction available : StaffAction.values()) {
                    if (actorRole.atLeast(available.minimum)) InstructionText.send(sender, "  " + usage(available, sender));
                }
                if (actorRole.atLeast(ServerRole.STAFF)) {
                    InstructionText.send(sender, microsoft ? "Use a Minecraft username or full Hill name, even offline. Example: /hillstaff info Neil Huang"
                            : "Use a known Minecraft username, even offline. Example: /hillstaff info AlexBuilder");
                }
                if (actorRole.atLeast(ServerRole.MODERATOR)) {
                    InstructionText.send(sender, "Durations use m, h, or d (up to 365 days), or permanent. Reasons must be plain text, up to " + MAX_REASON_LENGTH + " characters.");
                    if (microsoft) sender.sendMessage("Linked usernames share one school account. If a Hill name matches two people, use ign:<Minecraft username>.");
                }
                return true;
            }
            if (action == StaffAction.WHOAMI) {
                sender.sendMessage(sender instanceof ConsoleCommandSender ? "The server console has full staff authority."
                        : "Your server role: " + actorRole.label() + ".");
                return true;
            }
            String target = resolve(args[1], action);
            if (action == StaffAction.INFO) {
                showInfo(sender, target, args[1]);
                return true;
            }
            ServerRole assigned = null;
            if (action == StaffAction.ROLE) {
                try { assigned = ServerRole.parse(args[2]); }
                catch (IllegalArgumentException unknown) { throw new IllegalArgumentException("Usage: " + usage(action, sender)); }
            }
            UUID actorId = sender instanceof Player player ? player.getUniqueId() : null;
            Session actorSession = actorId == null ? null : sessions.get(actorId);
            if (actorId != null && !canManage(actorId, actorSession, actorRole, target, assigned)) {
                throw new SecurityException("You can manage only lower roles. Use the server console to appoint or change administrators.");
            }
            String actor = actorSession == null ? "console" : actorSession.subject;
            String verb = action.verb();
            String detail = assigned != null ? assigned.name() : action.timed() ? plainReason(args, 3)
                    : action == StaffAction.KICK ? plainReason(args, 2) : "";
            Instant expiration = action.timed() ? expires(args[2], clock.instant()) : Instant.MAX;
            ServerRole newRole = assigned;
            String requestedTarget = args[1];
            submit(() -> {
                // Recheck both the target mapping and the issuing session before writing. An offline historical
                // Microsoft role protects targets, but only the issuing session can confer Microsoft authority.
                if (actorId != null && (sessions.get(actorId) != actorSession || !sessionActive(actorSession)
                        || active(ban(actorId, actor)) || !effectiveRole(actorSession).atLeast(actorRole))) {
                    throw new SecurityException("Your role or sign-in changed before this request was saved.");
                }
                try {
                    if (!resolve(requestedTarget, action).equals(target)) throw new IllegalArgumentException();
                } catch (IllegalArgumentException changed) {
                    throw new SecurityException("The target changed before this request was saved. Check /hillstaff info and try again.");
                }
                if (actorId != null && !canManage(actorId, actorSession, actorRole, target, newRole)) {
                    throw new SecurityException("You cannot manage a peer or a higher role.");
                }
                if (action.staffGrant()) {
                    store.changeStaffGrant(target, action == StaffAction.GIVE, actor, clock.instant());
                } else {
                    store.change(target, verb, detail, actor, clock.instant(), expiration);
                }
            }, () -> {
                for (Player player : plugin.getServer().getOnlinePlayers()) {
                    if (!subject(player).equals(target) && !gameSubject(player.getUniqueId()).equals(target)) continue;
                    if (action == StaffAction.BAN || action == StaffAction.KICK) {
                        player.kick(Component.text((action == StaffAction.BAN ? "Banned: " : "Removed: ") + detail));
                    } else {
                        if (action == StaffAction.ROLE || action.staffGrant()) {
                            applyPermissions(player);
                            Session connected = sessions.get(player.getUniqueId());
                            if (connected != null && connected.directEntry && !hasAdministratorGrant(connected.subject)) {
                                player.kick(Component.text("Your administrator grant has changed. Reconnect to sign in."));
                                continue;
                            }
                        }
                        if (action.staffGrant()) {
                            player.sendMessage(Component.text(action == StaffAction.GIVE
                                    ? "You received a local Staff grant." : "Your local Staff grant was removed."));
                        } else {
                            player.sendMessage(Component.text("Staff updated your account: " + verb + "."));
                        }
                    }
                }
                if (action.staffGrant()) {
                    sender.sendMessage((action == StaffAction.GIVE ? "Granted local Staff access to " : "Removed the local Staff grant from ")
                            + requestedTarget + ".");
                } else {
                    sender.sendMessage("Saved " + verb + " for " + requestedTarget + ".");
                }
            }, sender);
        } catch (IllegalArgumentException | SecurityException exception) {
            InstructionText.send(sender, exception.getMessage() == null ? "Invalid staff command." : exception.getMessage());
        }
        return true;
    }

    private ServerRole senderRole(CommandSender sender) {
        if (sender instanceof ConsoleCommandSender) return ServerRole.ADMINISTRATOR;
        if (sender instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (sessionActive(session) && authenticated.test(player)) return effectiveRole(session);
        }
        throw new SecurityException("Sign in before using staff controls.");
    }
    private static StaffAction staffAction(String verb) {
        try { return StaffAction.valueOf(verb.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Unknown staff control. Use /hillstaff help for commands."); }
    }
    private static String usage(StaffAction action, CommandSender sender) {
        return action == StaffAction.ROLE && sender instanceof Player
                ? "/hillstaff role <target> <player|staff|moderator>" : action.usage();
    }
    private boolean canManage(UUID actorId, Session actor, ServerRole actorRole, String target, ServerRole assigned) {
        String linked = target.startsWith("game:") ? subject(UUID.fromString(target.substring(5))) : target;
        return actor != null && !actor.subject.equals(linked) && !gameSubject(actorId).equals(target)
                && !targetRole(target).atLeast(actorRole) && (assigned == null || !assigned.atLeast(actorRole));
    }
    private ServerRole targetRole(String target) {
        String linked = target.startsWith("game:") ? subject(UUID.fromString(target.substring(5))) : target;
        ServerRole role = higher(store.account(target).role(), store.account(linked).role());
        for (Session session : sessions.values()) {
            if (session.subject.equals(linked) && sessionActive(session)) role = higher(role, session.microsoft);
        }
        return role;
    }
    private void showInfo(CommandSender sender, String target, String requestedName) {
        var account = store.account(target);
        sender.sendMessage("Account: " + requestedName + ". Recorded role: " + targetRole(target).label() + ". Banned: " + active(account.ban())
                + ". Muted: " + active(account.mute()) + ".");
        knownProfiles().forEach((id, profile) -> {
            if (!profile.subject().equals(target)) return;
            String name = displayName.apply(profile);
            sender.sendMessage(name.isBlank() ? "Minecraft: " + profile.gameName() : name + " — Minecraft: " + profile.gameName());
            String game = gameSubject(id);
            if (game.equals(target)) return;
            var transport = store.account(game);
            if (active(transport.ban())) InstructionText.send(sender, "Separate game ban: /hillstaff unban game:" + profile.gameName());
            if (active(transport.mute())) InstructionText.send(sender, "Separate game mute: /hillstaff unmute game:" + profile.gameName());
        });
    }
    private Map<UUID, AccessStore.Profile> knownProfiles() {
        Map<UUID, AccessStore.Profile> profiles = new HashMap<>();
        store.profiles().forEach((id, profile) -> profiles.put(id, microsoft || profile.subject().equals(gameSubject(id)) ? profile
                : new AccessStore.Profile(gameSubject(id), profile.gameName(), profile.gameName())));
        sessions.forEach((id, session) -> profiles.put(id,
                new AccessStore.Profile(session.subject, session.gameName, session.displayName)));
        return profiles;
    }
    private String resolve(String text, StaffAction action) {
        if (text.startsWith("entra:")) { AccessStore.validateSubject(text); return text; }
        boolean explicitGame = text.startsWith("game:");
        UUID id = exactUuid(explicitGame ? text.substring(5) : text);
        if (explicitGame && id == null) {
            var accounts = knownProfiles().entrySet().stream().filter(entry -> entry.getValue().gameName().equalsIgnoreCase(text.substring(5)))
                    .map(Map.Entry::getKey).limit(2).toList();
            if (accounts.size() != 1) throw new IllegalArgumentException("Use the exact, unique Minecraft username after game:.");
            id = accounts.getFirst();
        }
        if (id != null) {
            if (explicitGame) AccessStore.validateSubject(gameSubject(id));
            String game = gameSubject(id);
            if (explicitGame && (action == StaffAction.UNBAN && store.account(game).ban() != null
                    || action == StaffAction.UNMUTE && store.account(game).mute() != null)) return game;
            if (!explicitGame && !sessions.containsKey(id) && store.profile(id).isEmpty()) {
                throw new IllegalArgumentException("That game UUID has not signed in yet. Use game:<UUID> to specify a transport explicitly.");
            }
            return subject(id);
        }
        return subjectForName(text, knownProfiles());
    }
    private static UUID exactUuid(String text) {
        try {
            UUID id = UUID.fromString(text);
            return id.toString().equalsIgnoreCase(text) ? id : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }
    private boolean matchesName(AccessStore.Profile profile, String name) {
        if (name.isBlank()) return false;
        if (name.regionMatches(true, 0, "ign:", 0, 4)) return profile.gameName().equalsIgnoreCase(name.substring(4));
        return profile.gameName().equalsIgnoreCase(name) || (microsoft && profile.subject().startsWith("entra:")
                && displayName.apply(profile).equalsIgnoreCase(name));
    }

    private String subjectForName(String name, Map<UUID, AccessStore.Profile> profiles) {
        var matches = profiles.values().stream().filter(profile -> matchesName(profile, name)).toList();
        if (matches.isEmpty()) throw new IllegalArgumentException("No known player has that name. Check the spelling or use their Minecraft username.");
        var matchedSubjects = matches.stream().map(AccessStore.Profile::subject).collect(java.util.stream.Collectors.toSet());
        if (matchedSubjects.size() != 1) {
            Map<String, String> owners = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            profiles.values().forEach(profile -> owners.merge(profile.gameName(), profile.subject(), (first, second) -> first.equals(second) ? first : ""));
            String handles = owners.entrySet().stream().filter(entry -> matchedSubjects.contains(entry.getValue()))
                    .limit(6).map(entry -> "ign:" + entry.getKey()).collect(java.util.stream.Collectors.joining(", "));
            throw new IllegalArgumentException("That name matches multiple players. " + (handles.isEmpty() ? "Ask for a unique current Minecraft username." : "Choose the intended username: " + handles + "."));
        }
        return matches.getFirst().subject();
    }

    private String[] nameArguments(StaffAction action, String[] args) {
        if (args.length < 3) return args;
        int end = args.length;
        if (action == StaffAction.ROLE) end--;
        else if (action.timed() || action == StaffAction.KICK) {
            var profiles = knownProfiles();
            int match = 0;
            String candidate = args[1];
            for (int index = 2; candidate.length() <= 200; index++) {
                String name = candidate;
                boolean atBoundary = !action.timed() || index == args.length || args[index].equalsIgnoreCase("permanent")
                        || args[index].matches("[1-9][0-9]{0,4}[mhd]");
                if (atBoundary && profiles.values().stream().anyMatch(profile -> matchesName(profile, name))) {
                    if (match != 0) throw new IllegalArgumentException("The command matches more than one player name. Use ign:<Minecraft username> or the Staff menu.");
                    match = index;
                }
                if (index == args.length) break;
                candidate += " " + args[index];
            }
            end = match == 0 ? 2 : match;
        }
        if (end <= 2) return args;
        String[] grouped = new String[args.length - end + 2];
        grouped[0] = args[0];
        grouped[1] = String.join(" ", Arrays.asList(args).subList(1, end));
        System.arraycopy(args, end, grouped, 2, args.length - end);
        return grouped;
    }

    /** Names select a known profile; its immutable school subject owns the recordings. */
    public String replaySubject(String target) {
        if (!microsoft) throw new IllegalArgumentException("School replay accounts are only available in Microsoft mode.");
        Map<UUID, AccessStore.Profile> profiles = knownProfiles();
        String subject;
        if (target.startsWith("entra:")) {
            AccessStore.validateSubject(target);
            if (profiles.values().stream().noneMatch(profile -> profile.subject().equals(target))) {
                throw new IllegalArgumentException("No verified school account matches that identifier.");
            }
            subject = target;
        } else {
            boolean explicitGame = target.startsWith("game:");
            if (explicitGame) AccessStore.validateSubject(target);
            UUID id = exactUuid(explicitGame ? target.substring(5) : target);
            var profile = id == null ? null : profiles.get(id);
            subject = id == null ? subjectForName(target, profiles) : profile == null ? "" : profile.subject();
        }
        if (!subject.startsWith("entra:")) throw new IllegalArgumentException("No verified school account matches that Minecraft identity.");
        return subject;
    }

    /** Caller must first enforce replay staff access (or console access). */
    public List<String> replayTargets(String prefix) {
        return nameHints(prefix, subject -> !microsoft || subject.startsWith("entra:"));
    }
    private List<String> nameHints(String prefix, Predicate<String> allowedSubject) {
        Map<String, String> subjects = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var profile : knownProfiles().values()) {
            String handle = prefix.regionMatches(true, 0, "ign:", 0, 4) ? "ign:" + profile.gameName() : profile.gameName();
            List<String> names = microsoft && profile.subject().startsWith("entra:") ? List.of(handle, displayName.apply(profile)) : List.of(handle);
            for (String name : names) {
                if (!name.isBlank() && name.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    subjects.merge(name, profile.subject(), (first, second) -> first.equals(second) ? first : "");
                }
            }
        }
        return subjects.entrySet().stream().filter(entry -> !entry.getValue().isEmpty() && allowedSubject.test(entry.getValue()))
                .map(Map.Entry::getKey).limit(MAX_SUGGESTIONS).toList();
    }
    static Instant expires(String duration, Instant now) {
        if (duration.equalsIgnoreCase("permanent")) return Instant.MAX;
        if (!duration.matches("[1-9][0-9]{0,4}[mhd]")) throw new IllegalArgumentException("Use a duration such as 10m, 2h, 7d, or permanent.");
        long number = Long.parseLong(duration.substring(0, duration.length() - 1));
        Duration value = switch (duration.charAt(duration.length() - 1)) {
            case 'm' -> Duration.ofMinutes(number); case 'h' -> Duration.ofHours(number); default -> Duration.ofDays(number);
        };
        if (value.compareTo(Duration.ofDays(365)) > 0) throw new IllegalArgumentException("Timed sanctions are limited to 365 days. Use permanent for longer sanctions.");
        return now.plus(value);
    }
    private static String plainReason(String[] args, int from) {
        String reason = String.join(" ", Arrays.copyOfRange(args, from, args.length));
        if (reason.isBlank() || reason.length() > MAX_REASON_LENGTH || reason.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT || c == 0x00a7)) {
            throw new IllegalArgumentException("Use a plain reason of 1 to " + MAX_REASON_LENGTH + " characters.");
        }
        return reason;
    }

    @FunctionalInterface private interface Write { void run() throws IOException; }
    private void submit(Write write, Runnable completed) { submit(write, completed, null); }
    private void submit(Write write, Runnable completed, CommandSender sender) {
        if (closing) throw new SecurityException("Moderation is stopping. Try again after restart.");
        try {
            writes.execute(() -> {
                try {
                    write.run();
                    if (!closing) plugin.getServer().getScheduler().runTask(plugin, completed);
                } catch (SecurityException denied) {
                    if (!closing && sender != null) plugin.getServer().getScheduler().runTask(plugin, () -> sender.sendMessage(denied.getMessage()));
                } catch (IOException | RuntimeException exception) {
                    plugin.getLogger().severe("Stopping Paper because moderation records could not be saved safely.");
                    if (!closing) plugin.getServer().getScheduler().runTask(plugin, () -> plugin.getServer().shutdown());
                }
            });
        } catch (RejectedExecutionException busy) { throw new SecurityException("Staff controls are busy. Try again shortly."); }
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        try {
            ServerRole actorRole = senderRole(sender);
            if (args.length <= 1) {
                String start = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
                return Arrays.stream(StaffAction.values()).filter(action -> actorRole.atLeast(action.minimum))
                        .map(StaffAction::verb).filter(verb -> verb.startsWith(start)).limit(MAX_SUGGESTIONS).toList();
            }
            StaffAction action = staffAction(args[0]);
            if (!actorRole.atLeast(action.minimum) || !action.hasTarget()) return List.of();
            UUID actorId = sender instanceof Player player ? player.getUniqueId() : null;
            Session actor = actorId == null ? null : sessions.get(actorId);
            String prefix = String.join(" ", Arrays.asList(args).subList(1, args.length));
            int offset = prefix.length() - args[args.length - 1].length();
            var hints = new java.util.ArrayList<>(nameHints(prefix, target -> !action.mutates() || actorId == null || canManage(actorId, actor, actorRole, target, null))
                    .stream().map(name -> name.substring(offset)).toList());
            if (args.length >= 3 && (action == StaffAction.ROLE || action.timed())) {
                String target;
                try { target = resolve(String.join(" ", Arrays.asList(args).subList(1, args.length - 1)), action); }
                catch (IllegalArgumentException unfinishedName) { return hints; }
                if (actorId != null && !canManage(actorId, actor, actorRole, target, null)) return hints;
                String start = args[args.length - 1].toLowerCase(Locale.ROOT);
                var values = action.timed() ? DURATIONS.stream() : Arrays.stream(ServerRole.values())
                        .filter(assigned -> actorId == null || !assigned.atLeast(actorRole)).map(assigned -> assigned.name().toLowerCase(Locale.ROOT));
                values.filter(value -> value.startsWith(start)).forEach(hints::add);
            }
            return hints;
        } catch (IllegalArgumentException | SecurityException ignored) { }
        return List.of();
    }
    @Override public void close() throws IOException {
        closing = true;
        writes.shutdown();
        try {
            if (!writes.awaitTermination(10, TimeUnit.SECONDS)) throw new IOException("Moderation writes have not finished. Keep the process stopped before restarting.");
        } catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IOException(exception); }
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            var attachment = permissions.remove(player.getUniqueId());
            if (attachment != null) player.removeAttachment(attachment);
        }
        store.close();
    }
}
