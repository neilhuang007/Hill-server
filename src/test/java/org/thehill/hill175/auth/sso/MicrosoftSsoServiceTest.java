package org.thehill.hill175.auth.sso;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MicrosoftSsoServiceTest {
    @TempDir Path directory;
    private final MutableClock clock = new MutableClock();
    private final SchoolIdentity person = SchoolIdentityStoreTest.identity("Hill Student");

    private MicrosoftSsoService service() throws Exception {
        return new MicrosoftSsoService(SsoConfigTest.config(), directory.resolve("identities.json"), clock, (c, v, n) -> person);
    }
    private static String ticket(String url) { return URI.create(url).getQuery().substring("ticket=".length()); }
    private static Map<String, String> query(String url) {
        Map<String, String> values = new HashMap<>();
        for (String piece : URI.create(url).getRawQuery().split("&")) {
            String[] pair = piece.split("=", 2);
            values.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return values;
    }
    private void authorize(MicrosoftSsoService service, UUID connection, String gameIdentity) {
        var browser = service.openBrowser(ticket(service.begin(connection, gameIdentity, "GameName")));
        service.completeBrowser(query(browser.url()).get("state"), browser.cookie(), "authorization-code");
    }

    @Test void directAdministratorEntryRequiresTheCanonicalGrantForTheVerifiedTransport() throws Exception {
        try (var service = service()) {
            UUID player = UUID.randomUUID();
            String gameIdentity = "java:" + player;
            assertTrue(service.assignedAdministrator(gameIdentity, player, "Builder").isEmpty());
            service.administratorGrant(("game:" + player)::equals);
            assertEquals(VerifiedSession.Origin.ADMIN_GRANT,
                    service.assignedAdministrator(gameIdentity, player, "Builder").orElseThrow().origin());
            UUID other = UUID.randomUUID();
            assertTrue(service.assignedAdministrator("java:" + other, other, "Builder").isEmpty());
            assertTrue(service.assignedAdministrator("java:" + other, player, "Builder").isEmpty());
            var connection = UUID.randomUUID();
            authorize(service, connection, gameIdentity);
            service.finishBrowserSignIn(connection);
            assertTrue(service.assignedAdministrator(gameIdentity, player, "Builder").isEmpty());
            var passwordAdmin = service.passwordAdministrator(gameIdentity, player, "Builder");
            assertEquals(person.participantKey(), passwordAdmin.participantKey());
            assertEquals(person.displayName(), passwordAdmin.displayName());
            assertEquals(VerifiedSession.Origin.ADMIN_PASSWORD, passwordAdmin.origin());
            service.administratorGrant(person.participantKey()::equals);
            var verified = service.assignedAdministrator(gameIdentity, player, "Renamed").orElseThrow();
            assertEquals(person.participantKey(), verified.participantKey());
            assertEquals(person.displayName(), verified.displayName());
            service.admissionGuard(subject -> { throw new SsoException("Banned"); });
            assertThrows(SsoException.class, () -> service.assignedAdministrator(gameIdentity, player, "Builder"));
        }
    }

    @Test void browserResultDoesNotEnrollUntilConsumedOnceByItsOwnConnection() throws Exception {
        try (var service = service()) {
            UUID connection = UUID.randomUUID();
            String gameIdentity = "java:" + UUID.randomUUID();
            var browser = service.openBrowser(ticket(service.begin(connection, gameIdentity, "GameName")));
            assertFalse(service.browserVerified(connection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));

            var proof = service.completeBrowser(query(browser.url()).get("state"), browser.cookie(), "authorization-code");
            assertEquals(person.displayName(), proof.displayName());
            assertEquals("GameName", proof.gameLabel());
            assertTrue(service.browserVerified(connection));
            assertTrue(service.nameLookup(person.participantKey()).isEmpty());
            UUID otherConnection = UUID.randomUUID();
            assertFalse(service.browserVerified(otherConnection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(otherConnection));

            var session = service.finishBrowserSignIn(connection);
            assertEquals(person.participantKey(), session.participantKey());
            assertEquals(clock.instant().plusSeconds(1800), session.expiresAt());
            assertEquals(person.displayName(), service.nameLookup(person.participantKey()).orElseThrow());
            assertFalse(service.hasPassword(gameIdentity));
            assertFalse(service.browserVerified(connection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));
        }
    }

    @Test void passwordsPersistPerAliasAndOneSchoolBanRejectsAllPasswordsAndFutureLinks() throws Exception {
        String first = "java:" + UUID.randomUUID();
        String second = "bedrock:12345";
        char[] firstPassword = "java-password".toCharArray();
        char[] secondPassword = "bedrock-password".toCharArray();
        try (var service = service()) {
            UUID connection = UUID.randomUUID();
            authorize(service, connection, first);
            var verified = service.finishBrowserSignIn(connection);
            assertFalse(service.hasPassword(first));
            assertThrows(SsoException.class, () -> service.savePassword(second, verified, firstPassword, false));
            service.savePassword(first, verified, firstPassword, false);
            UUID otherConnection = UUID.randomUUID();
            authorize(service, otherConnection, second);
            service.savePassword(second, service.finishBrowserSignIn(otherConnection), secondPassword, false);
        }
        try (var service = service()) {
            assertTrue(service.hasPassword(first));
            assertThrows(SsoException.class, () -> service.login(second, firstPassword));
            for (var login : java.util.List.of(service.login(first, firstPassword), service.login(second, secondPassword))) {
                assertEquals(person.participantKey(), login.participantKey());
                assertEquals(person.displayName(), login.displayName());
                assertTrue(login.viaPassword());
                assertThrows(SsoException.class, () -> service.savePassword(first, login, secondPassword, true));
            }
            UUID reset = UUID.randomUUID();
            authorize(service, reset, first);
            var resetProof = service.finishBrowserSignIn(reset);
            char[] replacement = "replacement-password".toCharArray();
            assertThrows(SsoException.class, () -> service.savePassword(first, resetProof, replacement, false));
            service.savePassword(first, resetProof, replacement, true);
            assertThrows(SsoException.class, () -> service.login(first, firstPassword));
            assertEquals(person.participantKey(), service.login(first, replacement).participantKey());
            UUID fresh = UUID.randomUUID();
            authorize(service, fresh, "bedrock:67890");
            service.admissionGuard(subject -> {
                if (subject.equals(person.participantKey())) throw new SsoException("Banned school account");
            });
            assertThrows(SsoException.class, () -> service.login(first, replacement));
            assertThrows(SsoException.class, () -> service.login(second, secondPassword));
            assertThrows(SsoException.class, () -> service.begin(UUID.randomUUID(), first, "RenamedPlayer"));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(fresh));
            assertFalse(service.browserVerified(fresh));
            service.admissionGuard(ignored -> { });
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(fresh));
        }
    }

    @Test void stateCookieAndReplayAreCheckedAndPkceMatchesExchange() throws Exception {
        String[] usedVerifier = {null}; String[] usedNonce = {null};
        try (var service = new MicrosoftSsoService(SsoConfigTest.config(), directory.resolve("identities.json"), clock,
                (code, verifier, nonce) -> { usedVerifier[0] = verifier; usedNonce[0] = nonce; return person; })) {
            var browser = service.openBrowser(ticket(service.begin(UUID.randomUUID(), "bedrock:12345", "GameName")));
            var params = query(browser.url());
            assertEquals("openid profile", params.get("scope"));
            assertEquals("S256", params.get("code_challenge_method"));
            assertEquals("select_account", params.get("prompt"));
            assertThrows(SsoException.class, () -> service.completeBrowser(params.get("state"), "x".repeat(43), "code"));
            assertThrows(SsoException.class, () -> service.completeBrowser("x".repeat(43), browser.cookie(), "code"));
            service.completeBrowser(params.get("state"), browser.cookie(), "code");
            assertEquals(params.get("nonce"), usedNonce[0]);
            assertEquals(params.get("code_challenge"), Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(usedVerifier[0].getBytes(StandardCharsets.US_ASCII))));
            assertThrows(SsoException.class, () -> service.completeBrowser(params.get("state"), browser.cookie(), "code"));
        }
    }

    @Test void cancelledBrowserResultCannotCarryOverToARejoinedAlias() throws Exception {
        try (var service = service()) {
            UUID connection = UUID.randomUUID();
            String gameIdentity = "bedrock:12345";
            authorize(service, connection, gameIdentity);
            assertTrue(service.browserVerified(connection));
            service.cancel(connection);
            assertFalse(service.browserVerified(connection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));
            assertTrue(service.nameLookup(person.participantKey()).isEmpty());

            clock.advance(11);
            UUID rejoined = UUID.randomUUID();
            var browser = service.openBrowser(ticket(service.begin(rejoined, gameIdentity, "GameName")));
            assertFalse(service.browserVerified(rejoined));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(rejoined));
            service.completeBrowser(query(browser.url()).get("state"), browser.cookie(), "authorization-code");
            assertTrue(service.browserVerified(rejoined));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));
            assertEquals(person.participantKey(), service.finishBrowserSignIn(rejoined).participantKey());
        }
    }

    @Test void challengeAndTokenExpiryBothLimitAuthorization() throws Exception {
        try (var service = service()) {
            UUID connection = UUID.randomUUID();
            authorize(service, connection, "bedrock:12345");
            clock.advance(300);
            assertFalse(service.browserVerified(connection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));
        }
        SchoolIdentity expiring = new SchoolIdentity(person.participantKey(), person.displayName(), clock.instant().plusSeconds(60));
        try (var service = new MicrosoftSsoService(SsoConfigTest.config(), directory.resolve("identities.json"), clock, (c, v, n) -> expiring)) {
            UUID connection = UUID.randomUUID();
            authorize(service, connection, "bedrock:12345");
            assertEquals(expiring.tokenExpiresAt(), service.finishBrowserSignIn(connection).expiresAt());
            UUID delayed = UUID.randomUUID();
            authorize(service, delayed, "bedrock:67890");
            clock.advance(60);
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(delayed));
            assertFalse(service.browserVerified(delayed));
        }
    }

    @Test void cancelDoesNotWaitForMicrosoftNetworkAndStaleCallbackDoesNotComplete() throws Exception {
        CountDownLatch entered = new CountDownLatch(1); CountDownLatch release = new CountDownLatch(1);
        try (var service = new MicrosoftSsoService(SsoConfigTest.config(), directory.resolve("identities.json"), clock,
                (c, v, n) -> { entered.countDown(); try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new SsoException("Interrupted"); } return person; });
             var executor = Executors.newSingleThreadExecutor()) {
            UUID connection = UUID.randomUUID();
            var browser = service.openBrowser(ticket(service.begin(connection, "bedrock:12345", "GameName")));
            var completion = executor.submit(() -> service.completeBrowser(query(browser.url()).get("state"), browser.cookie(), "code"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertTimeout(java.time.Duration.ofMillis(200), () -> service.cancel(connection));
            release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, completion::get);
            assertFalse(service.browserVerified(connection));
            assertThrows(SsoException.class, () -> service.finishBrowserSignIn(connection));
            assertTrue(service.nameLookup(person.participantKey()).isEmpty());
        } finally { release.countDown(); }
    }

    @Test void embeddedServerIsLoopbackAndRejectsUntrustedHostAndMalformedQueries() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        var base = SsoConfigTest.config();
        var config = new SsoConfig(base.tenantId(), base.clientId(), base.clientSecret(), base.requiredRole(), base.publicUrl(), port, 4);
        try (var service = new MicrosoftSsoService(config, directory.resolve("identities.json"), clock, (c, v, n) -> person)) {
            service.start();
            var connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/").toURL().openConnection();
            connection.setConnectTimeout(2000); connection.setReadTimeout(2000);
            assertEquals(400, connection.getResponseCode());
            assertEquals("no-store, max-age=0", connection.getHeaderField("Cache-Control"));
            connection.disconnect();
            assertTrue(http(port, "GET", "/auth/start?ticket=one&ticket=two", null).startsWith("HTTP/1.1 400"));
            assertTrue(http(port, "POST", "/auth/start", null).startsWith("HTTP/1.1 405"));
            UUID gameConnection = UUID.randomUUID();
            String browserUrl = service.begin(gameConnection, "bedrock:123456", "<Game&Name>");
            String qrPath = URI.create(MicrosoftSsoService.qrImageUrl(browserUrl).orElseThrow()).getPath();
            byte[] qrResponse = httpBytes(port, "GET", qrPath, null);
            String qrHeaders = new String(qrResponse, StandardCharsets.ISO_8859_1);
            int body = qrHeaders.indexOf("\r\n\r\n") + 4;
            assertTrue(qrHeaders.startsWith("HTTP/1.1 200"));
            assertEquals("image/png", responseHeader(qrHeaders.substring(0, body), "content-type"));
            assertEquals("no-store", responseHeader(qrHeaders.substring(0, body), "cache-control"));
            var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(qrResponse, body, qrResponse.length - body));
            assertNotNull(image);
            var qr = io.nayuki.qrcodegen.QrCode.encodeText(browserUrl, io.nayuki.qrcodegen.QrCode.Ecc.MEDIUM);
            int scale = image.getWidth() / (qr.size + 8);
            assertTrue(scale > 0);
            assertEquals((qr.size + 8) * scale, image.getHeight());
            for (int y = -4; y < qr.size + 4; y++) {
                for (int x = -4; x < qr.size + 4; x++) {
                    int rgb = image.getRGB((x + 4) * scale + scale / 2, (y + 4) * scale + scale / 2);
                    assertEquals(qr.getModule(x, y), rgb == java.awt.Color.BLACK.getRGB());
                }
            }
            String redirect = http(port, "GET", URI.create(browserUrl).getRawPath() + "?" + URI.create(browserUrl).getRawQuery(), null);
            assertTrue(redirect.startsWith("HTTP/1.1 302"));
            assertTrue(http(port, "GET", qrPath, null).startsWith("HTTP/1.1 410"));
            String cookie = responseHeader(redirect, "set-cookie");
            assertTrue(cookie.contains("Secure; HttpOnly; SameSite=Lax; Path=/"));
            String state = query(responseHeader(redirect, "location")).get("state");
            String callback = "/auth/microsoft/callback?state=" + state + "&code=authorization-code";
            String page = http(port, "GET", callback, cookie.split(";", 2)[0]);
            assertTrue(page.startsWith("HTTP/1.1 200"));
            assertEquals("no-store, max-age=0", responseHeader(page, "cache-control"));
            assertEquals("no-referrer", responseHeader(page, "referrer-policy"));
            assertTrue(responseHeader(page, "content-security-policy").contains("frame-ancestors 'none'"));
            assertTrue(page.contains("&lt;Game&amp;Name&gt;"));
            assertTrue(page.contains("Microsoft sign-in complete"));
            assertTrue(page.contains("Your sign-in will finish there automatically."));
            assertTrue(page.contains("/auth/assets/sign-in.css"));
            assertFalse(page.contains("/verify "));
            assertTrue(responseHeader(page, "set-cookie").contains("Max-Age=0"));
            assertTrue(service.browserVerified(gameConnection));
            assertTrue(service.nameLookup(person.participantKey()).isEmpty());
            assertEquals(person.participantKey(), service.finishBrowserSignIn(gameConnection).participantKey());
            assertFalse(service.browserVerified(gameConnection));
            assertTrue(http(port, "GET", callback, cookie.split(";", 2)[0]).startsWith("HTTP/1.1 400"));
        }
    }

    private static String http(int port, String method, String path, String cookie) throws Exception {
        return new String(httpBytes(port, method, path, cookie), StandardCharsets.UTF_8);
    }

    private static byte[] httpBytes(int port, String method, String path, String cookie) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            String request = method + " " + path + " HTTP/1.1\r\nHost: auth.example.test\r\nX-Forwarded-Proto: https\r\nConnection: close\r\n"
                    + (cookie == null ? "" : "Cookie: " + cookie + "\r\n") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return socket.getInputStream().readAllBytes();
        }
    }

    private static String responseHeader(String response, String name) {
        return response.lines().filter(line -> line.regionMatches(true, 0, name + ": ", 0, name.length() + 2))
                .map(line -> line.substring(name.length() + 2)).findFirst().orElseThrow();
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now();
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
