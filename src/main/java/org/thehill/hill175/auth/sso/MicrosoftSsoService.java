package org.thehill.hill175.auth.sso;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.thehill.hill175.auth.PasswordHasher;
import org.thehill.hill175.auth.sso.SchoolIdentityStore.GameCredential;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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

/** Browser callbacks cannot grant game access. Only the bound connection can consume a browser-only code. */
public final class MicrosoftSsoService implements AutoCloseable {
    static final Duration CHALLENGE_LIFETIME = Duration.ofMinutes(5);
    private static final Duration LEASE_LIFETIME = Duration.ofMinutes(30);
    private static final String COOKIE = "__Host-hill175";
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

    public synchronized String begin(UUID connectionId, String gameIdentity, String gameLabel) {
        Challenge challenge = issueChallenge(connectionId, gameIdentity, gameLabel);
        return config.publicUrl() + "/auth/start?ticket=" + challenge.ticket;
    }

    public synchronized String previewAuthorizationLink(UUID connectionId, String gameIdentity, String gameLabel) {
        Challenge challenge = issueChallenge(connectionId, gameIdentity, gameLabel);
        try {
            return openBrowser(challenge.ticket).url();
        } finally {
            challenges.remove(connectionId);
        }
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
        if (previous != null && previous.plusSeconds(10).isAfter(now)) {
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

    /** No network access. Success is returned only after the immutable identity association is durable. */
    public VerifiedSession confirm(UUID connectionId, String code) {
        Challenge challenge;
        PasswordProof grant;
        synchronized (this) {
            ensureOpen();
            purgeExpired();
            challenge = challenges.get(connectionId);
            if (challenge == null || challenge.identity == null || challenge.confirmationHash == null) {
                throw new SsoException("Finish Microsoft sign-in in your browser, then enter its confirmation code here.");
            }
            String normalized = code == null ? "" : code.replace("-", "").toUpperCase(java.util.Locale.ROOT);
            if (!normalized.matches("[A-HJ-NP-Z2-9]{10}")
                    || !MessageDigest.isEqual(challenge.confirmationHash, hash(normalized))) {
                if (++challenge.attempts >= 5) challenges.remove(connectionId);
                throw new SsoException("Invalid confirmation code. After five attempts, request a new sign-in link.");
            }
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
            identities.link(challenge.gameIdentity, challenge.identity, config.maxLinkedAccounts());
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

    /** Worker thread only. The caller owns and clears the password array. */
    public VerifiedSession savePassword(String gameIdentity, VerifiedSession proof, char[] password, boolean replaceExisting) {
        GameIdentity.validate(gameIdentity);
        PasswordProof grant = passwordProofs.get(gameIdentity);
        if (proof == null || proof.viaPassword() || grant == null || grant.proof != proof
                || !inTenant(proof.participantKey())) throw new SsoException(FRESH_PROOF_REQUIRED);
        // Serialize reuse of the same proof without making the browser monitor wait for PBKDF2 or disk.
        synchronized (grant) {
            requireFreshProof(gameIdentity, grant);
            if (identities.participantLookup(gameIdentity).filter(proof.participantKey()::equals).isEmpty()) {
                throw new SsoException(FRESH_PROOF_REQUIRED);
            }
            admissionGuard.accept(proof.participantKey());
            if (!replaceExisting && identities.credentialLookup(gameIdentity) != null) {
                throw new SsoException("A password is already set. Use the password reset option to replace it.");
            }
            if (!validPassword(password)) {
                throw new SsoException("Choose a password of 8–128 characters with no whitespace or control characters.");
            }
            var record = passwordHasher.hash(password);
            requireFreshProof(gameIdentity, grant);
            identities.savePassword(gameIdentity, proof.participantKey(), record, replaceExisting, () -> {
                // Check again after staging/fsync and immediately before replacing the private file.
                try { admissionGuard.accept(proof.participantKey()); }
                catch (RuntimeException exception) { throw new SsoException("School authorization could not be confirmed."); }
                requireFreshProof(gameIdentity, grant);
            });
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
        try {
            ensureOpen();
            GameIdentity.validate(gameIdentity);
            GameCredential credential = identities.credentialLookup(gameIdentity);
            if (credential == null || !inTenant(credential.participantKey())) throw passwordFailure();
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
            GameCredential current = identities.credentialLookup(gameIdentity);
            if (current == null || !current.participantKey().equals(participant)
                    || !current.password().equals(credential.password())) throw passwordFailure();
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
            switch (exchange.getRequestURI().getPath()) {
                case "/" -> page(exchange, 200, "Start in Minecraft", "Join the Hill 175 server and type /verify in game chat. Open the newest link and stay connected. After Microsoft sign-in, this page will give you a command to run in the same game.");
                case "/auth/ui/signin.css" -> asset(exchange, "signin.css", "text/css; charset=utf-8");
                case "/auth/ui/copy.js" -> asset(exchange, "copy.js", "text/javascript; charset=utf-8");
                case "/auth/ui/pixel.ttf" -> asset(exchange, "Silkscreen-Regular.ttf", "font/ttf");
                case "/auth/ui/font-license.txt" -> asset(exchange, "Silkscreen-OFL.txt", "text/plain; charset=utf-8");
                case "/auth/start" -> startBrowser(exchange, query.get("ticket"));
                case "/auth/microsoft/callback" -> callback(exchange, query);
                default -> page(exchange, 404, "Page not found", "Use the sign-in link provided in the game.");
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

    synchronized BrowserStart openBrowser(String ticket) {
        ensureOpen();
        purgeExpired();
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}")) throw unavailable();
        Challenge challenge = challenges.values().stream().filter(c -> c.ticket.equals(ticket)).findFirst().orElseThrow(MicrosoftSsoService::unavailable);
        if (challenge.state != null) throw unavailable();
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
            String code = escape(proof.code);
            sendPage(exchange, 200, "Finish in Minecraft",
                    "<p>Microsoft verified <strong>" + escape(proof.displayName) + "</strong>. Only continue if you are playing as <strong>"
                    + escape(proof.gameLabel) + "</strong>.</p>"
                    + "<section aria-labelledby=instruction><h2 id=instruction>Paste this into game chat</h2>"
                    + "<code id=command tabindex=\"0\">/verify " + code + "</code>"
                    + "<button type=button id=copy hidden>Copy command</button><span id=feedback role=status></span></section>"
                    + "<p>Return to the <strong>same game</strong>, open chat, paste the command and press <strong>Send</strong> or <strong>Enter</strong>.</p>"
                    + "<details><summary>Using the sign-in menu or need help?</summary><p>In the menu, enter just <code>" + code
                    + "</code>. If Minecraft asks for a server password, choose a new one there, not your Microsoft password. "
                    + "If you disconnected, rejoin and type <code>/verify</code> for a new link.</p></details>"
                    + "<p class=private>Keep this code private. Never use a code someone sends you.</p><script defer src=\"/auth/ui/copy.js\"></script>");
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
            String confirmation = confirmationCode();
            challenge.confirmationHash = hash(confirmation);
            challenge.identity = identity;
            challenge.verifier = null;
            challenge.nonce = null;
            challenge.cookieHash = null;
            return new BrowserProof(identity.displayName(), challenge.gameLabel, confirmation);
        }
    }

    private synchronized void purgeExpired() {
        Instant now = clock.instant();
        challenges.values().removeIf(challenge -> !challenge.expiresAt.isAfter(now));
        lastRequests.values().removeIf(created -> !created.plusSeconds(10).isAfter(now));
    }

    private void ensureOpen() { if (closed) throw new SsoException("School sign-in is unavailable. Contact event staff."); }
    private static SsoException unavailable() { return new SsoException("This request is no longer usable. Return to Minecraft and rejoin if you disconnected. Type /verify in game chat, open only the newest link, and stay in that game until you enter the browser code."); }
    private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private String confirmationCode() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 10; i++) code.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return code.toString();
    }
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

    private static void asset(HttpExchange exchange, String resource, String type) throws IOException {
        try (var input = MicrosoftSsoService.class.getResourceAsStream("/auth-ui/" + resource)) {
            if (input == null) {
                page(exchange, 404, "Page not found", "Return to the sign-in page.");
                return;
            }
            securityHeaders(exchange);
            exchange.getResponseHeaders().set("Content-Type", type);
            byte[] content = input.readAllBytes();
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        }
    }

    private static void securityHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store, max-age=0");
        headers.set("Pragma", "no-cache");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'none'; style-src 'self'; font-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        headers.set("Content-Type", "text/html; charset=utf-8");
    }

    private static void page(HttpExchange exchange, int status, String title, String message) throws IOException {
        sendPage(exchange, status, title, "<p>" + escape(message) + "</p>");
    }

    private static void sendPage(HttpExchange exchange, int status, String title, String bodyHtml) throws IOException {
        securityHeaders(exchange);
        String html = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + escape(title) + "</title><link rel=stylesheet href=\"/auth/ui/signin.css\">"
                + "<main><p class=brand>The Hill School · 175</p><h1>" + escape(title) + "</h1>" + bodyHtml + "</main></html>";
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
    private static String escape(String value) { return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"); }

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
    record BrowserProof(String displayName, String gameLabel, String code) { }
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
        byte[] confirmationHash;
        SchoolIdentity identity;
        boolean exchanging;
        int attempts;
        Challenge(UUID connectionId, String gameIdentity, String gameLabel, String ticket, Instant expiresAt) {
            this.connectionId = connectionId; this.gameIdentity = gameIdentity; this.gameLabel = gameLabel;
            this.ticket = ticket; this.expiresAt = expiresAt;
        }
    }
}
