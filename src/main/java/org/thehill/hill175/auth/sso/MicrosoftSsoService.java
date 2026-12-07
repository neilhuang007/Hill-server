package org.thehill.hill175.auth.sso;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.nayuki.qrcodegen.QrCode;
import org.thehill.hill175.auth.PasswordHasher;
import org.thehill.hill175.auth.sso.SchoolIdentityStore.GameCredential;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;

/** Microsoft callbacks verify a one-use challenge that only its original game connection can consume. */
public final class MicrosoftSsoService implements AutoCloseable {
    static final Duration CHALLENGE_LIFETIME = Duration.ofMinutes(5);
    /** How long one sign-in lease lasts. Connected players renew it while they stay admitted. */
    public static final Duration LEASE_LIFETIME = Duration.ofMinutes(30);
    private static final Duration LINK_COOLDOWN = Duration.ofSeconds(10);
    private static final String COOKIE = "__Host-hill175";
    private static final String QR_PREFIX = "/auth/qr/";
    private static final String QR_SUFFIX = ".png";
    private static final String START_QUERY = "/auth/start?ticket=";
    private static final int QR_MODULE_PIXELS = 8;
    private static final int QR_BORDER_MODULES = 4;
    private static final int MAX_PENDING = 1024;
    private static final int MAX_PASSWORD_PROOFS = 4096;
    private static final int MAX_PASSWORD_LIMIT_KEYS = 8192;
    private static final int PASSWORD_FAILURE_LIMIT = 5;
    private static final Duration PASSWORD_FAILURE_WINDOW = Duration.ofMinutes(15);
    private static final String PASSWORD_FAILURE = "Couldn’t sign in. Check your server password in /hillmenu. After five tries, wait 15 minutes or use /verify reset.";
    private static final String FRESH_PROOF_REQUIRED = "A fresh school verification for this game account is required.";
    private final SsoConfig config;
    private final Clock clock;
    private final OidcClient oidc;
    private final SchoolIdentityStore identities;
    private final PasswordHasher passwordHasher = new PasswordHasher();
    private final String tenantPrefix;
    private final SecureRandom random = new SecureRandom();
    private final byte[] hashKey = new byte[32];
    private final Map<UUID, Challenge> challenges = new HashMap<>();
    private final Map<String, Instant> lastRequests = new HashMap<>();
    private final Map<String, PasswordProof> passwordProofs = new ConcurrentHashMap<>();
    private final Map<String, PasswordAttempts> passwordAttempts = new HashMap<>();
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService housekeeping;
    private HttpServer server;
    private volatile boolean closed;
    private volatile java.util.function.Consumer<String> admissionGuard = participant -> { };

    public MicrosoftSsoService(SsoConfig config, Path identityStore) throws IOException {
        this(config, identityStore, Clock.systemUTC(), new MicrosoftOidcClient(config, Clock.systemUTC()));
    }

    MicrosoftSsoService(SsoConfig config, Path identityStore, Clock clock, OidcClient oidc) throws IOException {
        this.config = config;
        tenantPrefix = "entra:" + config.tenantId() + ":";
        this.clock = clock;
        this.oidc = oidc;
        identities = new SchoolIdentityStore(identityStore);
        random.nextBytes(hashKey);
        workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), task -> {
            Thread thread = new Thread(task, "hill175-sso-browser");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        housekeeping = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "hill175-sso-expiry");
            thread.setDaemon(true);
            return thread;
        });
        housekeeping.scheduleAtFixedRate(() -> {
            purgeExpired();
            Instant now = clock.instant();
            passwordProofs.values().removeIf(grant -> !grant.proof.expiresAt().isAfter(now));
            synchronized (passwordAttempts) {
                passwordAttempts.values().removeIf(attempts -> attempts.emptyAt(now));
            }
        }, 30, 30, TimeUnit.SECONDS);
    }

    public synchronized void start() throws IOException {
        ensureOpen();
        if (server != null) throw new IllegalStateException("SSO web service already started.");
        HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", config.port()), 32);
        created.createContext("/", this::handle);
        created.setExecutor(workers);
        created.start();
        server = created;
    }

    /** A browser link and the moment its challenge stops working. */
    public record SignInLink(String url, Instant expiresAt) { }

    public synchronized String begin(UUID connectionId, String gameIdentity, String gameLabel) {
        return beginLink(connectionId, gameIdentity, gameLabel).url();
    }

    public synchronized SignInLink beginLink(UUID connectionId, String gameIdentity, String gameLabel) {
        Challenge challenge = challenges.get(connectionId);
        if (challenge == null || challenge.state == null || !challenge.expiresAt.isAfter(clock.instant())) {
            challenge = issueChallenge(connectionId, gameIdentity, gameLabel);
        } else if (!challenge.gameIdentity.equals(gameIdentity)) {
            throw unavailable();
        }
        return new SignInLink(startUrl(challenge), challenge.expiresAt);
    }

    public synchronized String previewAuthorizationLink(UUID connectionId, String gameIdentity, String gameLabel) {
        return previewLink(connectionId, gameIdentity, gameLabel).url();
    }

    public synchronized SignInLink previewLink(UUID connectionId, String gameIdentity, String gameLabel) {
        Challenge challenge = issueChallenge(connectionId, gameIdentity, gameLabel);
        try {
            return new SignInLink(openBrowser(challenge.ticket).url(), challenge.expiresAt);
        } finally {
            challenges.remove(connectionId);
        }
    }

    /** In memory only. True while the connection still has an unexpired challenge that a browser can use. */
    public synchronized boolean hasPendingLink(UUID connectionId) {
        Challenge challenge = challenges.get(connectionId);
        return challenge != null && challenge.expiresAt.isAfter(clock.instant());
    }

    /** In memory only. How long this game account must wait before it may request another link. */
    public synchronized Duration linkCooldown(String gameIdentity) {
        Instant previous = lastRequests.get(gameIdentity);
        if (previous == null) return Duration.ZERO;
        Duration remaining = Duration.between(clock.instant(), previous.plus(LINK_COOLDOWN));
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }

    private Challenge issueChallenge(UUID connectionId, String gameIdentity, String gameLabel) {
        ensureOpen();
        if (connectionId == null) throw new IllegalArgumentException("Connection identifier is required.");
        GameIdentity.validate(gameIdentity);
        requireGameAdmission(gameIdentity);
        if (gameLabel == null || gameLabel.isBlank() || gameLabel.length() > 64) throw new IllegalArgumentException("Invalid game account label.");
        purgeExpired();
        Instant now = clock.instant();
        Instant previous = lastRequests.get(gameIdentity);
        if (previous != null && previous.plus(LINK_COOLDOWN).isAfter(now)) {
            throw new SsoException("Please wait ten seconds before requesting another sign-in link.");
        }
        if (challenges.size() >= MAX_PENDING && !challenges.containsKey(connectionId)) {
            throw new SsoException("School sign-in is busy. Try again shortly.");
        }
        if (lastRequests.size() >= MAX_PENDING && !lastRequests.containsKey(gameIdentity)) {
            throw new SsoException("School sign-in is busy. Try again shortly.");
        }
        challenges.remove(connectionId);
        discardPasswordProof(connectionId);
        Challenge challenge = new Challenge(connectionId, gameIdentity, gameLabel, token(), now.plus(CHALLENGE_LIFETIME));
        challenges.put(connectionId, challenge);
        lastRequests.put(gameIdentity, now);
        return challenge;
    }

    public synchronized boolean discardOpenedLink(UUID connectionId) {
        Challenge challenge = challenges.get(connectionId);
        return challenge != null && challenge.state != null && !challenge.exchanging && challenges.remove(connectionId, challenge);
    }

    public synchronized boolean browserVerified(UUID connectionId) {
        Challenge challenge = challenges.get(connectionId);
        return challenge != null && challenge.identity != null && challenge.expiresAt.isAfter(clock.instant());
    }

    /** Worker thread only. Consume this connection's verified challenge and persist the identity association. */
    public VerifiedSession finishBrowserSignIn(UUID connectionId) {
        Challenge challenge;
        PasswordProof grant;
        synchronized (this) {
            ensureOpen();
            purgeExpired();
            challenge = challenges.get(connectionId);
            if (challenge == null || challenge.identity == null) throw unavailable();
            Instant now = clock.instant();
            Instant expiry = challenge.identity.tokenExpiresAt().isBefore(now.plus(LEASE_LIFETIME))
                    ? challenge.identity.tokenExpiresAt() : now.plus(LEASE_LIFETIME);
            // Consume even when persistence refuses a conflict; the browser proof cannot be replayed.
            challenges.remove(connectionId);
            if (!expiry.isAfter(now)) throw new SsoException("School authorization expired. Request a new sign-in link.");
            if (!passwordProofs.containsKey(challenge.gameIdentity) && passwordProofs.size() >= MAX_PASSWORD_PROOFS) {
                throw new SsoException("School sign-in is busy. Try again shortly.");
            }
            grant = new PasswordProof(connectionId, new VerifiedSession(challenge.identity.participantKey(),
                    challenge.identity.displayName(), expiry, challenge.identity.role()));
            // Publish the grant before leaving the monitor so a concurrent cancel invalidates it too.
            passwordProofs.put(challenge.gameIdentity, grant);
        }
        try {
            admissionGuard.accept(challenge.identity.participantKey());
            identities.link(challenge.gameIdentity, challenge.identity, config.maxLinkedAccounts(),
                    () -> requireFreshProof(challenge.gameIdentity, grant));
            requireFreshProof(challenge.gameIdentity, grant);
            return grant.proof;
        } catch (RuntimeException exception) {
            passwordProofs.remove(challenge.gameIdentity, grant);
            throw exception;
        }
    }

    public synchronized void cancel(UUID connectionId) {
        challenges.remove(connectionId);
        discardPasswordProof(connectionId);
    }

    private void discardPasswordProof(UUID connectionId) {
        passwordProofs.values().removeIf(grant -> grant.connectionId.equals(connectionId));
    }

    /** In-memory only. A link from another tenant is not an enrolled account. */
    public boolean hasPassword(String gameIdentity) {
        ensureOpen();
        GameIdentity.validate(gameIdentity);
        GameCredential credential = identities.credentialLookup(gameIdentity);
        return credential != null && inTenant(credential.participantKey());
    }

    public boolean hasAdministratorPassword(String gameIdentity, VerifiedSession administrator) {
        return credentialFor(gameIdentity, administrator) != null;
    }

    private GameCredential credentialFor(String gameIdentity, VerifiedSession administrator) {
        if (administrator != null && administrator.participantKey().startsWith("game:")) {
            var password = identities.localAdminPassword(gameIdentity);
            return password == null ? null : new GameCredential(administrator.participantKey(), administrator.displayName(), password);
        }
        var credential = identities.credentialLookup(gameIdentity);
        if (credential == null || !inTenant(credential.participantKey())) return null;
        if (administrator != null && !administrator.participantKey().equals(credential.participantKey())) return null;
        return credential;
    }

    /** Called only after the unlock key or an authenticated transport has authorized first password setup. */
    public synchronized VerifiedSession beginAdministratorSetup(UUID connectionId, String gameIdentity, VerifiedSession administrator) {
        ensureOpen();
        GameIdentity.validate(gameIdentity);
        requireAdministratorAdmission(gameIdentity, administrator);
        if (hasAdministratorPassword(gameIdentity, administrator)) throw new SsoException("Use your existing server password.");
        purgeExpired();
        if (!passwordProofs.containsKey(gameIdentity) && passwordProofs.size() >= MAX_PASSWORD_PROOFS) {
            throw new SsoException("Password setup is busy. Try again shortly.");
        }
        var proof = administrator.withExpiry(clock.instant().plus(CHALLENGE_LIFETIME));
        passwordProofs.put(gameIdentity, new PasswordProof(connectionId, proof));
        return proof;
    }

    private void requireAdministratorAdmission(String gameIdentity, VerifiedSession administrator) {
        if (administrator.origin() != VerifiedSession.Origin.ADMIN_PASSWORD && administrator.origin() != VerifiedSession.Origin.ADMIN_GRANT) {
            throw new SsoException("Administrator setup is unavailable.");
        }
        requireGameAdmission(gameIdentity);
        admissionGuard.accept(administrator.participantKey());
        if (administrator.origin() == VerifiedSession.Origin.ADMIN_GRANT && !administratorGrant.test(administrator.participantKey())) {
            throw new SsoException("Your administrator grant has changed. Reconnect to sign in.");
        }
    }

    /** Worker thread only. The caller owns and clears the password array. */
    public VerifiedSession savePassword(String gameIdentity, VerifiedSession proof, char[] password, boolean replaceExisting) {
        GameIdentity.validate(gameIdentity);
        PasswordProof grant = passwordProofs.get(gameIdentity);
        if (proof == null || proof.viaPassword() || grant == null || grant.proof != proof) throw new SsoException(FRESH_PROOF_REQUIRED);
        boolean administrator = proof.origin() == VerifiedSession.Origin.ADMIN_GRANT || proof.origin() == VerifiedSession.Origin.ADMIN_PASSWORD;
        boolean local = administrator && proof.participantKey().startsWith("game:");
        if ((!local && !inTenant(proof.participantKey())) || (administrator && replaceExisting)) throw new SsoException(FRESH_PROOF_REQUIRED);
        // Serialize reuse of the same proof without making the browser monitor wait for PBKDF2 or disk.
        synchronized (grant) {
            requireFreshProof(gameIdentity, grant);
            if (!local && identities.participantLookup(gameIdentity).filter(proof.participantKey()::equals).isEmpty()) {
                throw new SsoException(FRESH_PROOF_REQUIRED);
            }
            admissionGuard.accept(proof.participantKey());
            if (!replaceExisting && credentialFor(gameIdentity, administrator ? proof : null) != null) {
                throw new SsoException("A password is already set. Use the password reset option to replace it.");
            }
            if (!validPassword(password)) {
                throw new SsoException("Choose a password of 8–128 characters with no whitespace or control characters.");
            }
            var record = passwordHasher.hash(password);
            requireFreshProof(gameIdentity, grant);
            Runnable beforeReplace = () -> {
                // Check again after staging/fsync and immediately before replacing the private file.
                try {
                    if (administrator) requireAdministratorAdmission(gameIdentity, proof);
                    else admissionGuard.accept(proof.participantKey());
                }
                catch (RuntimeException exception) { throw new SsoException("School authorization could not be confirmed."); }
                requireFreshProof(gameIdentity, grant);
            };
            if (local) identities.createLocalAdminPassword(gameIdentity, record, beforeReplace);
            else identities.savePassword(gameIdentity, proof.participantKey(), record, replaceExisting, beforeReplace);
            requireFreshProof(gameIdentity, grant);
            if (!passwordProofs.remove(gameIdentity, grant)) throw new SsoException(FRESH_PROOF_REQUIRED);
            synchronized (passwordAttempts) {
                for (String key : java.util.List.of(gameIdentity, proof.participantKey())) {
                    PasswordAttempts attempts = passwordAttempts.get(key);
                    if (attempts != null) attempts.failures.clear();
                }
            }
            return proof;
        }
    }

    /** Worker thread only. The caller owns and clears the password array. */
    public VerifiedSession login(String gameIdentity, char[] password) {
        return login(gameIdentity, password, null);
    }

    public VerifiedSession login(String gameIdentity, char[] password, VerifiedSession administrator) {
        try {
            ensureOpen();
            GameIdentity.validate(gameIdentity);
            GameCredential credential = credentialFor(gameIdentity, administrator);
            if (credential == null) throw passwordFailure();
            String participant = credential.participantKey();
            admissionGuard.accept(participant);
            PasswordAttempt attempt = reservePasswordAttempt(gameIdentity, participant);
            boolean verified = false;
            try {
                var record = credential.password();
                verified = validPassword(password) && passwordHasher.verify(password, record.saltBase64(),
                        record.hashBase64(), record.iterations());
                if (!verified) throw passwordFailure();
            } finally {
                finishPasswordAttempt(attempt, verified);
            }
            admissionGuard.accept(participant);
            ensureOpen();
            // Check that the verified record is still current and the store is still usable.
            GameCredential current = credentialFor(gameIdentity, administrator);
            if (current == null || !current.participantKey().equals(participant)
                    || !current.password().equals(credential.password())) throw passwordFailure();
            if (administrator != null) {
                requireAdministratorAdmission(gameIdentity, administrator);
                return administrator;
            }
            return VerifiedSession.passwordLogin(participant, current.displayName(), clock.instant().plus(LEASE_LIFETIME));
        } catch (RuntimeException exception) {
            // Do not leak whether this alias has a password, is rate-limited, or is banned.
            throw passwordFailure();
        }
    }

    private void requireFreshProof(String gameIdentity, PasswordProof grant) {
        ensureOpen();
        if (passwordProofs.get(gameIdentity) != grant || !grant.proof.expiresAt().isAfter(clock.instant())) {
            throw new SsoException(FRESH_PROOF_REQUIRED);
        }
    }

    private boolean inTenant(String participant) { return participant != null && participant.startsWith(tenantPrefix); }

    private static boolean validPassword(char[] password) {
        if (password == null || password.length < 8 || password.length > 128) return false;
        for (char c : password) {
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)) return false;
        }
        return true;
    }

    private PasswordAttempt reservePasswordAttempt(String game, String participant) {
        synchronized (passwordAttempts) {
            ensureOpen();
            Instant now = clock.instant();
            PasswordAttempts gameAttempts = passwordAttempts.get(game);
            PasswordAttempts participantAttempts = passwordAttempts.get(participant);
            if ((gameAttempts != null && gameAttempts.limitedAt(now))
                    || (participantAttempts != null && participantAttempts.limitedAt(now))) throw passwordFailure();
            int missing = (gameAttempts == null ? 1 : 0) + (participantAttempts == null ? 1 : 0);
            // Never evict a live limit to make space, which would let other aliases bypass it.
            if (passwordAttempts.size() + missing > MAX_PASSWORD_LIMIT_KEYS) throw passwordFailure();
            if (gameAttempts == null) {
                gameAttempts = new PasswordAttempts();
                passwordAttempts.put(game, gameAttempts);
            }
            if (participantAttempts == null) {
                participantAttempts = new PasswordAttempts();
                passwordAttempts.put(participant, participantAttempts);
            }
            gameAttempts.inFlight++;
            participantAttempts.inFlight++;
            return new PasswordAttempt(game, participant);
        }
    }

    private void finishPasswordAttempt(PasswordAttempt attempt, boolean success) {
        synchronized (passwordAttempts) {
            Instant now = clock.instant();
            finishPasswordAttempt(attempt.game, success, now);
            finishPasswordAttempt(attempt.participant, success, now);
        }
    }

    private void finishPasswordAttempt(String key, boolean success, Instant now) {
        PasswordAttempts attempts = passwordAttempts.get(key);
        if (attempts == null) return; // Service closed while a worker was still finishing.
        attempts.inFlight--;
        if (!success) attempts.failures.addLast(now);
        if (attempts.emptyAt(now)) passwordAttempts.remove(key);
    }

    private static SsoException passwordFailure() { return new SsoException(PASSWORD_FAILURE); }

    private java.util.function.Predicate<String> administratorGrant = subject -> false;

    public void administratorGrant(java.util.function.Predicate<String> check) {
        administratorGrant = java.util.Objects.requireNonNull(check);
    }

    public Optional<VerifiedSession> assignedAdministrator(String gameIdentity, UUID playerId, String gameName) {
        return administratorSession(gameIdentity, playerId, gameName, VerifiedSession.Origin.ADMIN_GRANT);
    }

    public Optional<VerifiedSession> assignedGameAdministrator(String gameIdentity, UUID playerId, String gameName) {
        GameIdentity.validate(gameIdentity);
        if (gameIdentity.startsWith("java:") && !gameIdentity.equals("java:" + playerId)) return Optional.empty();
        String subject = "game:" + playerId;
        if (!administratorGrant.test(subject)) return Optional.empty();
        var administrator = new VerifiedSession(subject, gameName, Instant.MAX,
                org.thehill.hill175.access.ServerRole.ADMINISTRATOR, VerifiedSession.Origin.ADMIN_GRANT);
        requireAdministratorAdmission(gameIdentity, administrator);
        return Optional.of(administrator);
    }

    public VerifiedSession offlinePasswordAdministrator(String gameIdentity, UUID playerId, String gameName) {
        if (!gameIdentity.equals("java:" + playerId)) throw new SsoException("Administrator account could not be identified.");
        requireGameAdmission(gameIdentity);
        VerifiedSession session = VerifiedSession.administrator(playerId, gameName);
        admissionGuard.accept(session.participantKey());
        return session;
    }

    public VerifiedSession passwordAdministrator(String gameIdentity, UUID playerId, String gameName) {
        return administratorSession(gameIdentity, playerId, gameName, VerifiedSession.Origin.ADMIN_PASSWORD)
                .orElseThrow(() -> new SsoException("Your Minecraft account could not be identified for administrator access."));
    }

    private Optional<VerifiedSession> administratorSession(String gameIdentity, UUID playerId, String gameName,
                                                          VerifiedSession.Origin origin) {
        GameIdentity.validate(gameIdentity);
        if (gameIdentity.startsWith("java:") && !gameIdentity.equals("java:" + playerId)) return Optional.empty();
        Optional<String> linked = identities.participantLookup(gameIdentity);
        if (linked.isPresent() && !inTenant(linked.get())) return Optional.empty();
        String subject = linked.orElse("game:" + playerId);
        if (origin == VerifiedSession.Origin.ADMIN_GRANT && !administratorGrant.test(subject)) return Optional.empty();
        admissionGuard.accept(subject);
        String name = linked.flatMap(identities::nameLookup).orElse(gameName);
        return Optional.of(new VerifiedSession(subject, name, Instant.MAX,
                org.thehill.hill175.access.ServerRole.ADMINISTRATOR, origin));
    }

    public Optional<String> nameLookup(String participantKey) { return identities.nameLookup(participantKey); }
    public void requireGameAdmission(String gameIdentity) { identities.participantLookup(gameIdentity).ifPresent(admissionGuard); }
    /** In memory only (no disk or network), so it is cheap enough to repeat while a player stays connected. */
    public void requireParticipantAdmission(String participantKey) { admissionGuard.accept(participantKey); }
    public void admissionGuard(java.util.function.Consumer<String> guard) { admissionGuard = java.util.Objects.requireNonNull(guard); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
          try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                page(exchange, 405, "Request not supported", "Use the sign-in link provided by the Minecraft server.");
                return;
            }
            if (!config.publicUrl().getHost().equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Host"))
                    || !"https".equals(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"))) {
                page(exchange, 400, "Invalid authentication host", "Open the HTTPS link provided in the game.");
                return;
            }
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/auth/assets/sign-in.css" -> asset(exchange, path, "text/css; charset=utf-8");
                case "/auth/assets/Minecraft-Tenv2.woff2", "/auth/assets/NotoSans-Regular.woff2" -> asset(exchange, path, "font/woff2");
                case "/auth/assets/Minecraft-Seven_v2.woff" -> asset(exchange, path, "font/woff");
                case "/" -> page(exchange, 200, "Hill: Minecraft Edition school sign-in", "Join Hill: Minecraft Edition and use /verify to receive your personal sign-in link.");
                case "/auth/start" -> startBrowser(exchange, query.get("ticket"));
                case "/auth/microsoft/callback" -> callback(exchange, query);
                default -> {
                    // The ticket sits in the path so Bedrock loads the picture like any image file.
                    if (path.startsWith(QR_PREFIX) && path.endsWith(QR_SUFFIX)) {
                        qrImage(exchange, path.substring(QR_PREFIX.length(), path.length() - QR_SUFFIX.length()));
                    } else {
                        page(exchange, 404, "Page not found", "Use the sign-in link provided in the game.");
                    }
                }
            }
          } catch (SsoException | IllegalArgumentException exception) {
              page(exchange, 400, "Invalid sign-in request", "Use /verify in the game to request a new sign-in link.");
          }
        } catch (IOException exception) {
            // A disconnected browser does not grant access; do not log callback URLs or response bodies.
        } catch (Exception exception) {
            // All expected errors are handled before closing the exchange. No token-bearing diagnostics.
        }
    }

    private void startBrowser(HttpExchange exchange, String ticket) throws IOException {
        BrowserStart started;
        try { started = openBrowser(ticket); }
        catch (SsoException exception) { page(exchange, 410, "Sign-in link unavailable", exception.getMessage()); return; }
        securityHeaders(exchange);
        exchange.getResponseHeaders().set("Set-Cookie", COOKIE + "=" + started.cookie
                + "; Secure; HttpOnly; SameSite=Lax; Path=/; Max-Age=300");
        exchange.getResponseHeaders().set("Location", started.url);
        exchange.sendResponseHeaders(302, -1);
    }

    /** Serves the QR code of a link nobody has opened yet. It never opens the challenge or consumes the ticket. */
    private void qrImage(HttpExchange exchange, String ticket) throws IOException {
        byte[] png;
        try { png = qrPng(startUrl(unopenedChallenge(ticket))); }
        catch (SsoException exception) { page(exchange, 410, "Sign-in link unavailable", exception.getMessage()); return; }
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "image/png");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, png.length);
        exchange.getResponseBody().write(png);
    }

    private static byte[] qrPng(String text) throws IOException {
        QrCode code = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
        int pixels = (code.size + 2 * QR_BORDER_MODULES) * QR_MODULE_PIXELS;
        BufferedImage image = new BufferedImage(pixels, pixels, BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < pixels; y++) {
            for (int x = 0; x < pixels; x++) {
                boolean dark = code.getModule(x / QR_MODULE_PIXELS - QR_BORDER_MODULES, y / QR_MODULE_PIXELS - QR_BORDER_MODULES);
                image.setRGB(x, y, dark ? 0xFF000000 : 0xFFFFFFFF);
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", bytes)) throw new IOException("No PNG writer is available.");
        return bytes.toByteArray();
    }

    /** The picture of a sign-in link's QR code, or empty when the link is not one of this service's start links. */
    public static Optional<String> qrImageUrl(String signInUrl) {
        int start = signInUrl == null ? -1 : signInUrl.indexOf(START_QUERY);
        if (start < 0) return Optional.empty();
        String ticket = signInUrl.substring(start + START_QUERY.length());
        if (!ticket.matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        return Optional.of(signInUrl.substring(0, start) + QR_PREFIX + ticket + QR_SUFFIX);
    }

    private String startUrl(Challenge challenge) { return config.publicUrl() + START_QUERY + challenge.ticket; }

    /** Finds the live challenge for a ticket that has not been opened in a browser. Read only. */
    private synchronized Challenge unopenedChallenge(String ticket) {
        ensureOpen();
        purgeExpired();
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}")) throw unavailable();
        Challenge challenge = challenges.values().stream().filter(c -> c.ticket.equals(ticket)).findFirst().orElseThrow(MicrosoftSsoService::unavailable);
        if (challenge.state != null) throw unavailable();
        return challenge;
    }

    synchronized BrowserStart openBrowser(String ticket) {
        Challenge challenge = unopenedChallenge(ticket);
        challenge.state = token();
        challenge.nonce = token();
        challenge.verifier = token();
        String cookie = token();
        challenge.cookieHash = hash(cookie);
        String pkce;
        try { pkce = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(challenge.verifier.getBytes(StandardCharsets.US_ASCII))); }
        catch (java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(); }
        String url = "https://login.microsoftonline.com/" + config.tenantId() + "/oauth2/v2.0/authorize?"
                + MicrosoftOidcClient.form(Map.of("client_id", config.clientId().toString(), "response_type", "code",
                "redirect_uri", config.callbackUrl().toString(), "scope", "openid profile", "response_mode", "query",
                "state", challenge.state, "nonce", challenge.nonce, "code_challenge", pkce,
                "code_challenge_method", "S256", "prompt", "select_account"));
        return new BrowserStart(url, cookie);
    }

    private void callback(HttpExchange exchange, Map<String, String> query) throws IOException {
        try {
            String cookie = cookie(exchange);
            BrowserProof proof = completeBrowser(query.get("state"), cookie, query.get("code"));
            exchange.getResponseHeaders().set("Set-Cookie", COOKIE + "=; Secure; HttpOnly; SameSite=Lax; Path=/; Max-Age=0");
            sendPage(exchange, 200, SignInPage.confirmation(proof.displayName, proof.gameLabel));
        } catch (SsoException exception) {
            page(exchange, 400, "Sign-in not completed", exception.getMessage());
        }
    }

    BrowserProof completeBrowser(String state, String cookie, String code) {
        Challenge challenge;
        synchronized (this) {
            ensureOpen();
            purgeExpired();
            if (state == null || cookie == null || state.length() != 43 || cookie.length() != 43) throw unavailable();
            challenge = challenges.values().stream().filter(c -> state.equals(c.state)).findFirst().orElseThrow(MicrosoftSsoService::unavailable);
            if (challenge.exchanging || !MessageDigest.isEqual(challenge.cookieHash, hash(cookie))) throw unavailable();
            // A state may exchange a code once, including provider denial or network failure.
            challenge.exchanging = true;
            if (code == null || code.isBlank() || code.length() > 8192) { challenges.remove(challenge.connectionId); throw unavailable(); }
        }
        SchoolIdentity identity;
        try { identity = oidc.exchange(code, challenge.verifier, challenge.nonce); }
        catch (RuntimeException exception) {
            synchronized (this) { challenges.remove(challenge.connectionId, challenge); }
            if (exception instanceof SsoException safe) throw safe;
            throw new SsoException("School sign-in is unavailable. Request a new link and try again.");
        }
        synchronized (this) {
            ensureOpen();
            purgeExpired();
            if (challenges.get(challenge.connectionId) != challenge) throw unavailable();
            if (!inTenant(identity.participantKey()) || !identity.tokenExpiresAt().isAfter(clock.instant())) {
                challenges.remove(challenge.connectionId);
                throw unavailable();
            }
            challenge.identity = identity;
            challenge.verifier = null;
            challenge.nonce = null;
            challenge.cookieHash = null;
            return new BrowserProof(identity.displayName(), challenge.gameLabel);
        }
    }

    private synchronized void purgeExpired() {
        Instant now = clock.instant();
        challenges.values().removeIf(challenge -> !challenge.expiresAt.isAfter(now));
        lastRequests.values().removeIf(created -> !created.plus(LINK_COOLDOWN).isAfter(now));
    }

    private void ensureOpen() { if (closed) throw new SsoException("School sign-in is unavailable. Contact event staff."); }
    private static SsoException unavailable() { return new SsoException("This sign-in request is invalid, already used or expired. Use /verify in the game for a new link."); }
    private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private byte[] hash(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException exception) { throw new IllegalStateException(); }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw == null) return result;
        if (raw.length() > 12 * 1024) throw unavailable();
        for (String part : raw.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length != 2) throw unavailable();
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            if (result.putIfAbsent(name, value) != null) throw unavailable();
        }
        return result;
    }

    private static String cookie(HttpExchange exchange) {
        String found = null;
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String part : header.split(";")) {
                String[] pair = part.strip().split("=", 2);
                if (pair.length == 2 && pair[0].equals(COOKIE)) {
                    if (found != null) throw unavailable();
                    found = pair[1];
                }
            }
        }
        return found;
    }

    private static void securityHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store, max-age=0");
        headers.set("Pragma", "no-cache");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'none'; style-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
        headers.set("Content-Type", "text/html; charset=utf-8");
    }

    private static void page(HttpExchange exchange, int status, String title, String message) throws IOException {
        sendPage(exchange, status, SignInPage.message(title, message));
    }

    private static void sendPage(HttpExchange exchange, int status, String html) throws IOException {
        securityHeaders(exchange);
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void asset(HttpExchange exchange, String path, String contentType) throws IOException {
        try (var resource = SignInPage.class.getResourceAsStream(path)) {
            if (resource == null) {
                page(exchange, 404, "Page not found", "Use the sign-in link provided in the game.");
                return;
            }
            securityHeaders(exchange);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            byte[] bytes = resource.readAllBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            challenges.clear();
            lastRequests.clear();
            passwordProofs.clear();
            java.util.Arrays.fill(hashKey, (byte) 0);
        }
        if (server != null) server.stop(0);
        workers.shutdownNow();
        housekeeping.shutdownNow();
        synchronized (passwordAttempts) { passwordAttempts.clear(); }
        try { identities.close(); } catch (IOException ignored) { }
    }

    private static final class PasswordProof {
        final UUID connectionId;
        final VerifiedSession proof;
        PasswordProof(UUID connectionId, VerifiedSession proof) {
            this.connectionId = connectionId;
            this.proof = proof;
        }
    }

    private record PasswordAttempt(String game, String participant) { }

    private static final class PasswordAttempts {
        final ArrayDeque<Instant> failures = new ArrayDeque<>();
        int inFlight;

        private void purge(Instant now) {
            failures.removeIf(failure -> !failure.plus(PASSWORD_FAILURE_WINDOW).isAfter(now));
        }
        boolean limitedAt(Instant now) {
            purge(now);
            return failures.size() + inFlight >= PASSWORD_FAILURE_LIMIT;
        }
        boolean emptyAt(Instant now) {
            purge(now);
            return failures.isEmpty() && inFlight == 0;
        }
    }

    interface OidcClient { SchoolIdentity exchange(String code, String pkceVerifier, String nonce); }
    record BrowserStart(String url, String cookie) { }
    record BrowserProof(String displayName, String gameLabel) { }
    private static final class Challenge {
        final UUID connectionId;
        final String gameIdentity;
        final String gameLabel;
        final String ticket;
        final Instant expiresAt;
        String state;
        String nonce;
        String verifier;
        byte[] cookieHash;
        SchoolIdentity identity;
        boolean exchanging;
        Challenge(UUID connectionId, String gameIdentity, String gameLabel, String ticket, Instant expiresAt) {
            this.connectionId = connectionId; this.gameIdentity = gameIdentity; this.gameLabel = gameLabel;
            this.ticket = ticket; this.expiresAt = expiresAt;
        }
    }
}
