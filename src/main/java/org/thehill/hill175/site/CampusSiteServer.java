package org.thehill.hill175.site;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Serves the public campus tour and its fixed asset routes. */
public final class CampusSiteServer implements AutoCloseable {
    private static final int maxAssetBytes = 512 * 1024;
    private static final int maxImageBytes = 8 * 1024 * 1024;
    private static final Map<String, String> pageResources = Map.of(
            "/landing.css", "text/css; charset=utf-8", "/home.css", "text/css; charset=utf-8",
            "/launcher.js", "text/javascript; charset=utf-8", "/launcher-guide.html", "text/html; charset=utf-8",
            "/map-preload.js", "text/javascript; charset=utf-8",
            "/visit.js", "text/javascript; charset=utf-8", "/favicon.svg", "image/svg+xml");
    /** The sign-in and download pages' theme, shared by the homepage. */
    private static final Map<String, String> themeResources = Map.of(
            "download.css", "text/css; charset=utf-8", "sign-in.css", "text/css; charset=utf-8",
            "Minecraft-Tenv2.woff2", "font/woff2", "NotoSans-Regular.woff2", "font/woff2",
            "Minecraft-Seven_v2.woff", "font/woff");
    private static final Set<String> assetFiles = Set.of(
            "stone.png", "parchment.png", "wood.png", "button.png", "button-active.png", "button-disabled.png",
            "frame.png", "divider.png", "footer-divider.png", "crest.png", "arrow-next.png", "arrow-back.png",
            "divider-left.png", "divider-center.png", "divider-right.png", "divider-fill.png",
            "footer-divider-left.png", "footer-divider-center.png", "footer-divider-right.png", "footer-divider-fill.png",
            "window-tl.png", "window-tr.png", "window-bl.png", "window-br.png", "window-tc.png", "window-bc.png",
            "window-top.png", "window-bottom.png", "window-left.png", "window-right.png",
            "minecraft.woff2", "item-compass_16.png");
    private static final Set<String> launcherFiles = Set.of(
            "HillMinecraft-Players-Windows.zip", "HillMinecraft-Players-macOS.zip");
    private final Path assetDirectory;
    private final CampusSiteFiles campusSite;
    private final int configuredPort;
    private final ThreadPoolExecutor workers;
    private final CampusActivity activity;
    private final boolean adminEnabled;
    private HttpServer server;
    private boolean isClosed;

    public CampusSiteServer(int port, Path assetDirectory) {
        this(port, assetDirectory, assetDirectory.resolve("campus-site"));
    }

    public CampusSiteServer(int port, Path assetDirectory, Path campusDirectory) {
        this(port, assetDirectory, campusDirectory, null, false);
    }

    /** With activity, counts page views; with adminEnabled, also opens the staff dashboard origin on loopback. */
    public CampusSiteServer(int port, Path assetDirectory, Path campusDirectory, CampusActivity activity, boolean adminEnabled) {
        if (adminEnabled && activity == null) throw new IllegalArgumentException("Activity is required for the admin origin.");
        this.activity = activity;
        this.adminEnabled = adminEnabled;
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Campus site port must be 0..65535.");
        configuredPort = port;
        this.assetDirectory = Objects.requireNonNull(assetDirectory, "Campus site asset directory is required.").toAbsolutePath().normalize();
        this.campusSite = new CampusSiteFiles(Objects.requireNonNull(campusDirectory, "Campus site directory is required."));
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), task -> {
            Thread worker = new Thread(task, "hill175-campus-site");
            worker.setDaemon(true);
            return worker;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public synchronized void start() throws IOException {
        if (isClosed) throw new IllegalStateException("Campus site service is closed.");
        if (server != null) throw new IllegalStateException("Campus site service is already started.");
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", configuredPort), 32);
            server.createContext("/", this::handle);
            server.setExecutor(workers);
            if (activity != null) {
                activity.start();
                if (adminEnabled) activity.startAdmin(workers);
            }
            server.start();
        } catch (IOException | RuntimeException exception) {
            close();
            throw exception;
        }
    }

    public synchronized int port() {
        return server == null ? configuredPort : server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            securityHeaders(exchange);
            if (!exchange.getRequestMethod().equals("GET") && !exchange.getRequestMethod().equals("HEAD")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                respond(exchange, 405, "text/plain; charset=utf-8", "Method not allowed.");
                return;
            }
            try {
                route(exchange);
            } catch (IllegalArgumentException exception) {
                notFound(exchange);
            } catch (IOException | RuntimeException exception) {
                respond(exchange, 503, "application/json; charset=utf-8", "{\"error\":\"Campus site temporarily unavailable.\"}");
            }
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        if (path == null || path.length() > 256 || path.contains("%") || path.contains("\\") || path.contains("..")) {
            notFound(exchange);
            return;
        }
        if (exchange.getRequestURI().getRawQuery() != null) { notFound(exchange); return; }
        if (path.equals("/health")) { respond(exchange, 200, "application/json; charset=utf-8", "{\"status\":\"ok\"}"); return; }
        if (path.equals("/robots.txt")) { respond(exchange, 200, "text/plain; charset=utf-8", "User-agent: *\nDisallow: /\n"); return; }
        if (path.equals("/player-faq.html")) {
            exchange.getResponseHeaders().set("Location", "/#player-faq");
            exchange.sendResponseHeaders(301, -1);
            return;
        }
        if (path.equals("/") || path.equals("/visit/")) {
            boolean tour = path.equals("/visit/");
            String page = tour ? "/campus-site/visit.html" : "/campus-site/landing.html";
            if (resource(exchange, page, "text/html; charset=utf-8") && activity != null && exchange.getRequestMethod().equals("GET")) {
                activity.pageView(tour);
            }
            return;
        }
        if (path.startsWith("/launchers/")) { launcher(exchange, path.substring("/launchers/".length())); return; }
        if (campusSite.serve(exchange, path)) return;
        if (path.equals("/campus-pack.zip") || path.equals("/campus-map.png")) { campusAsset(exchange, path); return; }
        if (pageResources.containsKey(path)) { resource(exchange, "/campus-site" + path, pageResources.get(path)); return; }
        if (path.startsWith("/theme/") && themeResources.containsKey(path.substring(7))) {
            resource(exchange, "/auth/assets/" + path.substring(7), themeResources.get(path.substring(7)));
            return;
        }
        if (path.startsWith("/assets/")) { asset(exchange, path.substring(8)); return; }
        notFound(exchange);
    }

    private boolean resource(HttpExchange exchange, String classpathName, String contentType) throws IOException {
        try (InputStream stream = CampusSiteServer.class.getResourceAsStream(classpathName)) {
            if (stream == null) { notFound(exchange); return false; }
            byte[] bytes = stream.readNBytes(maxAssetBytes + 1);
            if (bytes.length > maxAssetBytes) throw new IOException("Campus site resource is too large.");
            respond(exchange, 200, contentType, bytes);
            return true;
        }
    }

    private void asset(HttpExchange exchange, String name) throws IOException {
        if (!assetFiles.contains(name)) { notFound(exchange); return; }
        Path target = assetDirectory.resolve(name);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { notFound(exchange); return; }
        Path realRoot = assetDirectory.toRealPath();
        if (!target.toRealPath().getParent().equals(realRoot)) { notFound(exchange); return; }
        try (InputStream stream = Files.newInputStream(target)) {
            byte[] bytes = stream.readNBytes(maxAssetBytes + 1);
            if (bytes.length > maxAssetBytes) { notFound(exchange); return; }
            respond(exchange, 200, name.equals("minecraft.woff2") ? "font/woff2" : "image/png", bytes);
        }
    }

    private void campusAsset(HttpExchange exchange, String path) throws IOException {
        Path target = assetDirectory.resolve(path.substring(1));
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { notFound(exchange); return; }
        if (!target.toRealPath().getParent().equals(assetDirectory.toRealPath())) { notFound(exchange); return; }
        try (InputStream stream = Files.newInputStream(target)) {
            byte[] bytes = stream.readNBytes(maxImageBytes + 1);
            if (bytes.length > maxImageBytes) { notFound(exchange); return; }
            respond(exchange, 200, path.endsWith(".zip") ? "application/zip" : "image/png", bytes);
        }
    }

    private void launcher(HttpExchange exchange, String name) throws IOException {
        if (!launcherFiles.contains(name)) { notFound(exchange); return; }
        Path directory = assetDirectory.resolve("launchers");
        Path target = directory.resolve(name);
        if (!Files.isDirectory(assetDirectory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            notFound(exchange);
            return;
        }
        Path realTarget = assetDirectory.toRealPath().resolve("launchers").resolve(name);
        if (!target.toRealPath().equals(realTarget)) { notFound(exchange); return; }
        try (var file = Files.newByteChannel(realTarget, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long length = file.size();
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/zip");
            headers.set("Content-Disposition", "attachment; filename=\"" + name + "\"");
            headers.set("Content-Length", Long.toString(length));
            boolean head = exchange.getRequestMethod().equals("HEAD");
            exchange.sendResponseHeaders(200, head || length == 0 ? -1 : length);
            if (!head && length > 0) Channels.newInputStream(file).transferTo(exchange.getResponseBody());
        }
    }

    private void securityHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store, max-age=0");
        headers.set("Pragma", "no-cache");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("X-Robots-Tag", "noindex, nofollow, noarchive");
        headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
        headers.set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    }

    private void notFound(HttpExchange exchange) throws IOException {
        respond(exchange, 404, "application/json; charset=utf-8", "{\"error\":\"Not found.\"}");
    }

    private void respond(HttpExchange exchange, int status, String contentType, String text) throws IOException {
        respond(exchange, status, contentType, text.getBytes(StandardCharsets.UTF_8));
    }

    private void respond(HttpExchange exchange, int status, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
        boolean isHead = exchange.getRequestMethod().equals("HEAD");
        exchange.sendResponseHeaders(status, isHead ? -1 : bytes.length);
        if (!isHead) exchange.getResponseBody().write(bytes);
    }

    @Override public synchronized void close() {
        if (isClosed) return;
        isClosed = true;
        if (server != null) server.stop(0);
        if (activity != null) activity.close();
        workers.shutdownNow();
    }
}
