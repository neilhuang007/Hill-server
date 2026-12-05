package org.thehill.hill175.download;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class DownloadPage {
    static boolean asset(HttpExchange exchange, String path) throws IOException {
        String name = path.substring("/student-map/assets/".length());
        String type = switch (name) {
            case "sign-in.css", "download.css" -> "text/css; charset=utf-8";
            case "Minecraft-Tenv2.woff2", "NotoSans-Regular.woff2" -> "font/woff2";
            case "Minecraft-Seven_v2.woff" -> "font/woff";
            default -> null;
        };
        if (type == null) return false;
        try (var in = DownloadPage.class.getResourceAsStream("/auth/assets/" + name)) {
            if (in == null) return false;
            byte[] bytes = in.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        return true;
    }

    static void show(HttpExchange exchange, int status, String title, String message, String action, String href) throws IOException {
        String link = action == null ? "" : "<a class=\"download-action\" href=\"" + href + "\">" + action + "</a>";
        String html = """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta name="referrer" content="no-referrer">
                <title>%1$s | Hill: Minecraft Edition</title><link rel="stylesheet" href="/student-map/assets/download.css">
                </head><body><main><p class="eyebrow">Hill: Minecraft Edition · Java Edition</p><h1>%1$s</h1>
                <p>%2$s</p>%3$s</main></body></html>
                """.formatted(title, message, link);
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
