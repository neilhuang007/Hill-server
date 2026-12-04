package org.thehill.hill175.gallery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CampusDownloadAccessTest {
    @TempDir Path root;

    @Test void previousInstallArtifactsAreNotAvailableOnThePublicWebsite() throws Exception {
        var archive = root.resolve("downloads/hill-campus.zip");
        Files.createDirectories(archive.getParent());
        Files.writeString(archive, "old private world data");
        Files.writeString(root.resolve("download-password.properties"), "old private password verifier");
        Files.createDirectories(root.resolve("assets"));
        Files.writeString(root.resolve("assets/join-java-address.jpg"), "old private join instructions");
        var publisher = new EntryGalleryPublisher(root.resolve("gallery"), List.of());
        try (var server = new GalleryHttpServer(0, publisher, root.resolve("assets"), root)) {
            server.start();
            var client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();
            for (String path : List.of("/download", "/download/", "/downloads/hill-campus.zip", "/download.html",
                    "/download.js", "/download-password.properties", "/welcome.html", "/welcome.js", "/landing.js",
                    "/site-assets/join-java-address.jpg", "/downloads%2fhill-campus.zip", "/student-map/")) {
                for (String method : List.of("GET", "HEAD")) {
                    var request = HttpRequest.newBuilder(URI.create(base + path))
                            .method(method, HttpRequest.BodyPublishers.noBody()).build();
                    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(404, response.statusCode(), method + " " + path);
                    assertFalse(response.body().contains("old private"));
                    assertTrue(response.headers().firstValue("Location").isEmpty());
                }
            }
            var post = HttpRequest.newBuilder(URI.create(base + "/downloads/hill-campus.zip"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("password=any")).build();
            assertEquals(405, client.send(post, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }
}
