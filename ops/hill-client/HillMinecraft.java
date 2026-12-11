import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

public final class HillMinecraft {
    static final String SERVER = "minecraft.thehill.org";
    static final String VERSION = "26.2";
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private static LauncherWindow window;

    public static void main(String[] args) {
        try {
            if (Runtime.version().feature() < 25) {
                throw new IOException("Open the bundled Hill Minecraft application to use Java 25.");
            }
            String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
            String system = os.contains("mac") ? "osx" : os.contains("windows") ? "windows" : "linux";
            Path home = Path.of(System.getProperty("user.home"),
                    system.equals("osx") ? "Library/Application Support/Hill Minecraft" : ".hill-minecraft");
            Files.createDirectories(home);
            try (var channel = FileChannel.open(home.resolve("launcher.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) throw new IOException("Hill Minecraft is already running.");
                String fixedName = null;
                try (var stream = HillMinecraft.class.getResourceAsStream("/fixed-player.txt")) {
                    if (stream != null) fixedName = new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
                }
                launch(home, system, choosePlayer(fixedName));
            }
        } catch (Exception e) {
            e.printStackTrace(System.err);
            if (!GraphicsEnvironment.isHeadless()) {
                JOptionPane.showMessageDialog(null, e.toString(), "Hill Minecraft", JOptionPane.ERROR_MESSAGE);
            }
            System.exit(1);
        } finally {
            if (window != null) SwingUtilities.invokeLater(window::close);
        }
    }

    private static String choosePlayer(String fixedName) throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            if (fixedName == null) throw new IOException("Open the launcher on your desktop to enter a username.");
            return fixedName;
        }
        SwingUtilities.invokeAndWait(() -> window = new LauncherWindow(fixedName));
        return window.player();
    }

    private static void launch(Path home, String system, String player) throws Exception {
        Path game = Files.createDirectories(home.resolve("game"));
        Path cache = Files.createDirectories(home.resolve("cache"));
        var files = new ArrayList<GameFile>();
        for (String manifest : List.of(system + ".tsv", "assets.tsv")) {
            for (String row : lines(manifest)) {
                String[] f = row.split("\t");
                files.add(new GameFile(f[0].equals("jar"), cache.resolve(f[1]),
                        Long.parseLong(f[2]), f[3], URI.create(f[4])));
            }
        }
        prepare(files);
        Path natives = Files.createDirectories(home.resolve("natives"));
        String classpath = files.stream().filter(GameFile::jar).map(f -> f.path().toString())
                .collect(Collectors.joining(File.pathSeparator));
        String uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + player).getBytes(StandardCharsets.UTF_8)).toString();
        var values = Map.ofEntries(
                Map.entry("auth_player_name", player), Map.entry("auth_uuid", uuid),
                Map.entry("auth_access_token", "0"), Map.entry("clientid", ""), Map.entry("auth_xuid", ""),
                Map.entry("version_name", VERSION), Map.entry("version_type", "release"),
                Map.entry("game_directory", game.toString()), Map.entry("assets_root", cache.resolve("assets").toString()),
                Map.entry("natives_directory", natives.toString()), Map.entry("classpath", classpath),
                Map.entry("launcher_name", "hill"), Map.entry("launcher_version", "1"),
                Map.entry("path", cache.resolve("log-config.xml").toString()),
                Map.entry("quickPlayPath", game.resolve("quickplay.json").toString()),
                Map.entry("quickPlayMultiplayer", SERVER));
        Path java = Path.of(System.getProperty("java.home"), "bin", system.equals("windows") ? "javaw.exe" : "java");
        var command = new ArrayList<>(List.of(java.toString(), "-Xmx3G"));
        for (String arg : lines(system + ".args")) {
            for (var entry : values.entrySet()) {
                arg = arg.replace("${" + entry.getKey() + "}", entry.getValue());
            }
            command.add(arg);
        }
        try {
            Files.writeString(game.resolve("options.txt"), "onboardAccessibility:false\n", StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException ignored) {
            // The player's existing settings take precedence.
        }
        report("Joining " + SERVER + " as " + player, 100);
        Path log = home.resolve("game-console.log");
        var child = new ProcessBuilder(command).directory(game.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (window != null) SwingUtilities.invokeLater(window::close);
        if (child.waitFor() != 0) throw new IOException("Minecraft closed with an error. See " + log);
    }

    private static void prepare(List<GameFile> files) throws Exception {
        report("Checking game files. First setup needs internet.", 0);
        var pool = Executors.newFixedThreadPool(12);
        var done = new ExecutorCompletionService<Long>(pool);
        try {
            for (GameFile file : files) done.submit(() -> { file.install(); return file.size(); });
            long total = files.stream().mapToLong(GameFile::size).sum();
            long bytes = 0;
            int last = -1;
            for (int i = 0; i < files.size(); i++) {
                bytes += done.take().get();
                int percent = (int) (100 * bytes / total);
                if (percent / 5 > last) {
                    report("Preparing Minecraft " + VERSION + "   " + percent + "%", percent);
                    last = percent / 5;
                }
            }
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private record GameFile(boolean jar, Path path, long size, String hash, URI uri) {
        boolean valid(Path file) throws Exception {
            if (!Files.isRegularFile(file) || Files.size(file) != size) return false;
            var digest = MessageDigest.getInstance("SHA-1");
            try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
                stream.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest()).equals(hash);
        }

        void install() throws Exception {
            if (valid(path)) return;
            Files.createDirectories(path.getParent());
            Path tmp = Files.createTempFile(path.getParent(), "download-", ".part");
            try {
                var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(3)).GET().build();
                for (int attempt = 1; ; attempt++) {
                    try {
                        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofFile(tmp,
                                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
                        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                        if (!valid(tmp)) throw new IOException("File checksum mismatch");
                        Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                        return;
                    } catch (IOException e) {
                        if (attempt == 3) throw new IOException("Could not install " + uri + "\n" + e.getMessage(), e);
                        Thread.sleep(500L * attempt);
                    }
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static List<String> lines(String resource) throws IOException {
        InputStream stream = HillMinecraft.class.getResourceAsStream("/" + resource);
        if (stream == null) throw new IOException("Missing launcher resource " + resource);
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return reader.lines().toList();
        }
    }

    private static void report(String message, int percent) {
        System.out.println(message);
        if (window != null) SwingUtilities.invokeLater(() -> window.update(message, percent));
    }
}
