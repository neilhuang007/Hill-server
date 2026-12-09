package org.thehill.hill175.site;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

final class ActivityPage {
    private record Asset(String path, String type) {}

    private static final Asset page = new Asset("/activity/activity.html", "text/html; charset=utf-8");
    private static final Map<String, Asset> assets = Map.of(
            "asset=css", new Asset("/activity/activity.css", "text/css; charset=utf-8"),
            "asset=js", new Asset("/activity/activity.js", "text/javascript; charset=utf-8"),
            "asset=icon", new Asset("/campus-site/favicon.svg", "image/svg+xml"),
            "asset=ten", new Asset("/auth/assets/Minecraft-Tenv2.woff2", "font/woff2"),
            "asset=seven", new Asset("/auth/assets/Minecraft-Seven_v2.woff", "font/woff"),
            "asset=noto", new Asset("/auth/assets/NotoSans-Regular.woff2", "font/woff2"));

    static void serve(HttpExchange exchange, CampusActivity activity) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "private, no-store");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("X-Frame-Options", "DENY");
            headers.set("X-Robots-Tag", "noindex, nofollow, noarchive");
            headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
            var uri = exchange.getRequestURI();
            if (!"minecraft.thehill.org".equals(exchange.getRequestHeaders().getFirst("Host")) || uri.isAbsolute()
                    || !"/admin/password".equals(uri.getRawPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            boolean head = "HEAD".equals(exchange.getRequestMethod());
            if (!head && !"GET".equals(exchange.getRequestMethod())) {
                headers.set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] bytes;
            String query = uri.getRawQuery();
            if ("asset=data".equals(query)) {
                headers.set("Content-Type", "application/json; charset=utf-8");
                bytes = activity.json().getBytes(StandardCharsets.UTF_8);
            } else {
                Asset asset = query == null ? page : assets.get(query);
                if (asset == null) { exchange.sendResponseHeaders(404, -1); return; }
                try (var input = ActivityPage.class.getResourceAsStream(asset.path())) {
                    if (input == null) { exchange.sendResponseHeaders(503, -1); return; }
                    bytes = input.readAllBytes();
                }
                headers.set("Content-Type", asset.type());
            }
            headers.set("Content-Length", Integer.toString(bytes.length));
            exchange.sendResponseHeaders(200, head ? -1 : bytes.length);
            if (!head) exchange.getResponseBody().write(bytes);
        }
    }
}
