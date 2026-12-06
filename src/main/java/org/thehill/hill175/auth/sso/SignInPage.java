package org.thehill.hill175.auth.sso;

final class SignInPage {
    private SignInPage() { }

    static String confirmation(String displayName, String gameLabel) {
        return layout("Microsoft sign-in complete", """
                <p>Signed in as <strong><bdi>%s</bdi></strong> for the Minecraft connection
                <strong><bdi>%s</bdi></strong>.</p>
                <p>Return to Minecraft to finish signing in. Java players enrolling for the first time will choose a server password.</p>
                """.formatted(escape(displayName), escape(gameLabel)));
    }

    static String message(String title, String message) {
        return layout(title, "<p>" + escape(message) + "</p>");
    }

    private static String layout(String title, String content) {
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>%1$s | Hill: Minecraft Edition</title>
                  <link rel="stylesheet" href="/auth/assets/sign-in.css">
                </head>
                <body>
                  <main>
                    <p class="eyebrow">Minecraft server sign-in</p>
                    <h1>%1$s</h1>
                    %2$s
                  </main>
                </body>
                </html>
                """.formatted(escape(title), content);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
