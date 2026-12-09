import org.thehill.hill175.site.CampusActivity;
import org.thehill.hill175.site.CampusSiteServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Starts the standalone LAN tour, or a local website preview without Minecraft.
 * Arguments: root, port, site directory, then optionally the web and game activity snapshot paths.
 */
public class CampusSitePreview {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath();
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8788;
        Path site = args.length > 2 ? Path.of(args[2]).toAbsolutePath() : root.resolve("runtime/campus-site-v79");
        if (args.length == 4 || args.length > 5) {
            throw new IllegalArgumentException("Supply both web and game snapshot paths, or neither for a local preview.");
        }
        boolean persistent = args.length == 5;
        Path webFile;
        Path gameFile;
        if (persistent) {
            webFile = Path.of(args[3]).toAbsolutePath().normalize();
            gameFile = Path.of(args[4]).toAbsolutePath().normalize();
            if (webFile.equals(gameFile)) throw new IllegalArgumentException("Web and game snapshot paths must differ.");
        } else {
            Path previewState = Files.createTempDirectory("hill175-preview-activity-");
            previewState.toFile().deleteOnExit();
            webFile = previewState.resolve("web.tsv");
            webFile.toFile().deleteOnExit();
            gameFile = previewState.resolve("game.tsv");
        }
        // The staff dashboard origin opens only for the installed tour, never for a local preview.
        boolean adminEnabled = persistent && "true".equals(System.getenv("HILL175_ACTIVITY_ADMIN_ENABLED"));
        var server = new CampusSiteServer(port, root.resolve("runtime/gallery-assets"), site,
                new CampusActivity(webFile, gameFile), adminEnabled);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
        System.out.println("Hill campus: http://127.0.0.1:" + server.port());
        new CountDownLatch(1).await();
    }
}
