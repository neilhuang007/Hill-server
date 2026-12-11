package org.thehill.hill175.download;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.ui.BedrockForms;
import org.thehill.hill175.ui.BedrockSignInQr;
import org.thehill.hill175.ui.InstructionText;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

public final class StudentMapDownloadService implements CommandExecutor, AutoCloseable {
    private static final String ROUTE = "/student-map/";
    @FunctionalInterface
    public interface SnapshotCopy {
        void finish() throws IOException;
    }

    /** The part of a snapshot that does not need the game thread. Runs on a builder thread. */
    public interface SnapshotPlan {
        SnapshotCopy copyInto(Path emptyPrivateDirectory) throws IOException;

        /** True when the copy must run on the game thread; the service then supplies the directory there (development stores only). */
        default boolean needsGameThread() { return false; }
    }

    public interface CampusSource {
        String ownedCampus(Player player) throws IOException;
        SnapshotCopy snapshot(Player player, String campus, Path emptyPrivateDirectory) throws IOException;

        /** Runs on the game thread: validate and save the world. File walking and copying belong in the returned plan. */
        default SnapshotPlan prepare(Player player, String campus) throws IOException {
            return directory -> snapshot(player, campus, directory);
        }
    }

    private record Prompt(Player session, String campus, String nonce, Instant expires) { }
    private final Map<java.util.UUID, Prompt> prompts = new HashMap<>();
    private final CampusSource campuses;
    private final Path stateDir;
    private final URI publicBase;
    private final int port;
    private final Predicate<Player> authenticated;
    private final MapDownloadTickets tickets;
    private final MapDownloadAudit audit;
    private final StoneLedger stoneLedger;
    private final ThreadPoolExecutor httpWorkers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> daemon(task, "hill175-map-http"), new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor builders = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<>(), task -> daemon(task, "hill175-map-build"), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService housekeeping = Executors.newSingleThreadScheduledExecutor(task -> daemon(task, "hill175-map-cleanup"));
    private final Map<String, CompletableFuture<Artifact>> builds = new HashMap<>();
    private final Map<String, MapDownloadTickets.Ticket> issuedLinks = new HashMap<>();
    private final Set<Path> artifacts = new HashSet<>();
    private final Map<Path, Integer> inFlight = new HashMap<>();
    private BedrockForms bedrock;
    private HttpServer server;
    private boolean closed;
    private Instant nextSnapshot = Instant.MIN;
    /** Runs player-facing steps (chat, forms) on the game thread. Inline when no server is running, as in unit tests. */
    private volatile Executor gameThread = StudentMapDownloadService::runOnGameThread;

    public static Optional<StudentMapDownloadService> fromEnvironment(Path pluginData, Predicate<Player> authenticated, CampusSource campuses) {
        return fromEnvironment(System.getenv(), pluginData, authenticated, campuses);
    }

    static Optional<StudentMapDownloadService> fromEnvironment(Map<String, String> env, Path pluginData,
                                                               Predicate<Player> authenticated, CampusSource campuses) {
        if (env.get("HILL175_STUDENT_DOWNLOAD_EXPORT") != null)
            throw new IllegalArgumentException("Remove HILL175_STUDENT_DOWNLOAD_EXPORT; only owned personal campuses can be downloaded.");
        String url = env.get("HILL175_STUDENT_DOWNLOAD_URL");
        if (url == null && "microsoft".equals(env.get("HILL175_AUTH_MODE"))) {
            String origin = env.get("HILL175_AUTH_PUBLIC_URL");
            if (origin != null) url = URI.create(origin).resolve(ROUTE).toString();
        }
        if (url == null || url.isBlank()) {
            if (env.get("HILL175_STUDENT_DOWNLOAD_PORT") != null)
                throw new IllegalArgumentException("Configure HILL175_STUDENT_DOWNLOAD_URL before setting a download port.");
            return Optional.empty();
        }
        int port = Integer.parseInt(env.getOrDefault("HILL175_STUDENT_DOWNLOAD_PORT", "8791"));
        return Optional.of(new StudentMapDownloadService(pluginData.resolve("student-downloads"), URI.create(url), port, authenticated, campuses));
    }

    public StudentMapDownloadService(Path stateDir, URI publicBase, int port, Predicate<Player> authenticated, CampusSource campuses) {
        if (!"https".equalsIgnoreCase(publicBase.getScheme()) || publicBase.getHost() == null
                || publicBase.getRawUserInfo() != null || publicBase.getRawQuery() != null || publicBase.getRawFragment() != null
                || !ROUTE.equals(publicBase.getRawPath()))
            throw new IllegalArgumentException("Public download URL must be HTTPS and end in /student-map/ without a query.");
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid download port.");
        this.campuses = java.util.Objects.requireNonNull(campuses);
        this.stateDir = stateDir.toAbsolutePath().normalize();
        this.publicBase = publicBase;
        this.port = port;
        this.authenticated = java.util.Objects.requireNonNull(authenticated);
        this.tickets = new MapDownloadTickets(this.stateDir.resolve("fingerprints.tsv"));
        this.stoneLedger = new StoneLedger(this.stateDir);
        this.audit = new MapDownloadAudit(this.stateDir.resolve("transfers.tsv"));
    }

    public synchronized void start() throws IOException {
        if (closed || server != null) throw new IllegalStateException("Download service already started or closed.");
        if (Files.isSymbolicLink(stateDir)) throw new IOException("Download state directory may not be a symlink.");
        Files.createDirectories(stateDir);
        privatePermissions(stateDir, true);
        try (DirectoryStream<Path> previous = Files.newDirectoryStream(stateDir, "prepared-map-*.zip")) {
            for (Path file : previous) {
                if (!Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
            }
        }
        try (DirectoryStream<Path> previous = Files.newDirectoryStream(stateDir, "marked-region-*.tmp")) {
            for (Path file : previous) if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
        }
        try (DirectoryStream<Path> previous = Files.newDirectoryStream(stateDir, "personal-snapshot-*")) {
            for (Path directory : previous) deleteSnapshot(directory);
        }
        HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        created.createContext(ROUTE, this::handle);
        created.setExecutor(httpWorkers);
        created.start();
        server = created;
        housekeeping.scheduleAtFixedRate(this::cleanup, 1, 1, TimeUnit.MINUTES);
    }

    public void bedrockForms(BedrockForms forms) {
        bedrock = forms;
    }

    /** Overrides how player-facing steps are handed back to the game thread. */
    void gameThread(Executor executor) {
        gameThread = java.util.Objects.requireNonNull(executor);
    }

    private static void runOnGameThread(Runnable task) {
        if (Bukkit.getServer() == null || Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        Bukkit.getScheduler().runTask(JavaPlugin.getProvidingPlugin(StudentMapDownloadService.class), task);
    }

    public synchronized int port() {
        return server == null ? port : server.getAddress().getPort();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can request a map copy.");
            return true;
        }
        if (!authenticated.test(player)) {
            player.sendMessage("Sign in before requesting a map copy.");
            return true;
        }
        try {
            if (args.length == 0) {
                String campus = campuses.ownedCampus(player);
                if (campus == null || campus.isBlank()) throw new IOException("No personal campus");
                String nonce = java.util.UUID.randomUUID().toString();
                synchronized (this) {
                    if (closed || server == null || (prompts.size() >= 1024 && !prompts.containsKey(player.getUniqueId())))
                        throw new IllegalStateException("Map downloads are busy. Please try again later.");
                    prompts.put(player.getUniqueId(), new Prompt(player, campus, nonce, Instant.now().plusSeconds(300)));
                }
                player.sendMessage(DownloadTerms.TEXT);
                player.sendMessage(Component.text("[Accept]", net.kyori.adventure.text.format.NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/download accept " + nonce))
                        .append(Component.text("  [Decline]", net.kyori.adventure.text.format.NamedTextColor.RED)
                                .clickEvent(ClickEvent.runCommand("/download decline " + nonce))));
                if (bedrock != null && bedrock.isBedrock(player)) {
                    Runnable decline = () -> onCommand(player, command, label, new String[]{"decline", nonce});
                    if (!bedrock.show(player, "Personal campus download", DownloadTerms.TEXT, java.util.List.of("Accept", "Decline"),
                            index -> onCommand(player, command, label, new String[]{index == 0 ? "accept" : "decline", nonce}), decline))
                        player.sendMessage(Component.text("To accept, type ", InstructionText.BODY)
                                .append(InstructionText.action("/download accept " + nonce))
                                .append(Component.text(". Otherwise let the request expire.")));
                }
            } else if (args.length == 2 && (args[0].equals("accept") || args[0].equals("decline"))) {
                Prompt prompt;
                synchronized (this) {
                    prompt = prompts.get(player.getUniqueId());
                    if (prompt == null || prompt.session() != player || !prompt.nonce().equals(args[1]) || !Instant.now().isBefore(prompt.expires())) {
                        InstructionText.send(player, "That choice is no longer active. Type /download to review the terms again.");
                        return true;
                    }
                    prompts.remove(player.getUniqueId());
                }
                if (args[0].equals("decline")) player.sendMessage("Download declined. No new copy or link was created.");
                else if (!prompt.campus().equals(campuses.ownedCampus(player))) InstructionText.send(player, "Your campus changed. Type /download to start again.");
                else issueCopy(player, prompt.campus());
            } else InstructionText.send(player, "Type /download, then choose Accept or Decline in chat.");
        } catch (IOException | RuntimeException failure) {
            InstructionText.send(player, "Could not prepare your campus. Use /party home, then try /download again. If this continues, contact staff.");
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Personal campus download unavailable: " + failure.getClass().getSimpleName());
        }
        return true;
    }

    private void issueCopy(Player player, String campus) throws IOException {
        if (Instant.now().isBefore(nextSnapshot) || builders.getActiveCount() >= builders.getMaximumPoolSize()) {
            InstructionText.send(player, "Campus downloads are busy. Try /download again in a moment.");
            return;
        }
        MapDownloadTickets.Ticket ticket;
        try {
            ticket = tickets.reserve(player.getUniqueId(), Instant.now());
        } catch (IllegalStateException limit) {
            InstructionText.send(player, limit.getMessage());
            return;
        }
        nextSnapshot = Instant.now().plusSeconds(5);
        PreparedCopy prepared;
        try {
            prepared = prepareOnGameThread(player, campus);
        } catch (IOException | RuntimeException failure) {
            tickets.revoke(ticket.token());
            recordFailedAttempt(ticket);
            throw failure;
        }
        startBuild(player, ticket, prepared);
    }

    /** What the game thread leaves for the builder: the plan, plus the finished copy when it had to run on the game thread. */
    private record PreparedCopy(SnapshotPlan plan, Path directory, SnapshotCopy copy) { }

    /** Game thread: validates and saves the world. Only development file stores also copy here, within a short bound. */
    private PreparedCopy prepareOnGameThread(Player player, String campus) throws IOException {
        SnapshotPlan plan = campuses.prepare(player, campus);
        if (!plan.needsGameThread()) return new PreparedCopy(plan, null, null);
        Path directory = createPrivateDirectory();
        try {
            return new PreparedCopy(plan, directory, plan.copyInto(directory));
        } catch (IOException | RuntimeException failure) {
            deleteQuietly(directory);
            throw failure;
        }
    }

    /** Registers the build and hands every blocking step (disk records, directory, inventory walk) to a builder thread. */
    private void startBuild(Player player, MapDownloadTickets.Ticket ticket, PreparedCopy prepared) throws IOException {
        CompletableFuture<Artifact> future = new CompletableFuture<>();
        synchronized (this) {
            if (closed) {
                discard(ticket, prepared);
                throw new IOException("Snapshot expired or closed");
            }
            builds.put(ticket.token(), future);
        }
        future.thenAccept(artifact -> { synchronized (this) { artifacts.add(artifact.file()); } });
        try {
            builders.execute(() -> runBuild(future, player, ticket, prepared));
        } catch (RejectedExecutionException busy) {
            synchronized (this) { builds.remove(ticket.token()); }
            discard(ticket, prepared);
            InstructionText.send(player, "Campus downloads are busy. Try /download again in a moment.");
        }
    }

    private void discard(MapDownloadTickets.Ticket ticket, PreparedCopy prepared) {
        tickets.cancel(ticket.token());
        if (prepared.directory() != null) deleteQuietly(prepared.directory());
    }

    private void runBuild(CompletableFuture<Artifact> future, Player player, MapDownloadTickets.Ticket ticket, PreparedCopy prepared) {
        try {
            future.complete(issueThenBuild(player, ticket, prepared));
        } catch (Throwable failure) {
            future.completeExceptionally(failure);
        }
    }

    /** Builder thread: durable records and the snapshot first, then the link goes to the player, then the ZIP is built. */
    private Artifact issueThenBuild(Player player, MapDownloadTickets.Ticket ticket, PreparedCopy prepared) {
        IssuedCopy issued;
        try {
            issued = issue(ticket, prepared);
        } catch (IOException | RuntimeException failure) {
            abandon(player, ticket, failure);
            throw new IllegalStateException("Could not prepare map copy.", failure);
        }
        announceLink(player, ticket);
        return build(ticket, issued.directory(), issued.copy());
    }

    private record IssuedCopy(Path directory, SnapshotCopy copy) { }

    private IssuedCopy issue(MapDownloadTickets.Ticket ticket, PreparedCopy prepared) throws IOException {
        Path snapshot = prepared.directory();
        try {
            tickets.persist(ticket);
            audit.append(Instant.now(), DownloadTerms.ACCEPT_EVENT, ticket.player(), ticket.fingerprint(), "PENDING", 0);
            if (snapshot == null) snapshot = createPrivateDirectory();
            SnapshotCopy copy = prepared.copy() != null ? prepared.copy() : prepared.plan().copyInto(snapshot);
            requireOpen(ticket);
            audit.append(Instant.now(), "ISSUED", ticket.player(), ticket.fingerprint(), "PENDING", 0);
            synchronized (this) { issuedLinks.put(ticket.token(), ticket); }
            IssuedCopy issued = new IssuedCopy(snapshot, copy);
            snapshot = null;
            return issued;
        } finally {
            if (snapshot != null) deleteQuietly(snapshot);
        }
    }

    private synchronized void requireOpen(MapDownloadTickets.Ticket ticket) throws IOException {
        if (closed || !Instant.now().isBefore(ticket.expires())) throw new IOException("Snapshot expired or closed");
    }

    private Path createPrivateDirectory() throws IOException {
        Path directory = Files.createTempDirectory(stateDir, "personal-snapshot-");
        privatePermissions(directory, true);
        return directory;
    }

    private void abandon(Player player, MapDownloadTickets.Ticket ticket, Exception failure) {
        tickets.revoke(ticket.token());
        try { audit.append(Instant.now(), "BUILD_FAILED", ticket.player(), ticket.fingerprint(), "PENDING", 0); }
        catch (IOException auditError) { failure.addSuppressed(auditError); }
        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Personal campus download unavailable: " + failure.getClass().getSimpleName());
        try {
            gameThread.execute(() -> InstructionText.send(player, "Could not prepare your campus. Use /party home, then try /download again. If this continues, contact staff."));
        } catch (RuntimeException closing) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "The player could not be told that the download failed.");
        }
    }

    /** The game thread could not prepare the copy; keep the same acceptance and failure trail, written off the game thread. */
    private void recordFailedAttempt(MapDownloadTickets.Ticket ticket) {
        try {
            housekeeping.execute(() -> {
                try {
                    tickets.persist(ticket);
                    audit.append(Instant.now(), DownloadTerms.ACCEPT_EVENT, ticket.player(), ticket.fingerprint(), "PENDING", 0);
                    audit.append(Instant.now(), "BUILD_FAILED", ticket.player(), ticket.fingerprint(), "PENDING", 0);
                } catch (IOException | RuntimeException unavailable) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "A failed download attempt could not be audited.");
                }
            });
        } catch (RejectedExecutionException closing) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "A failed download attempt was not audited because downloads are closing.");
        }
    }

    private void announceLink(Player player, MapDownloadTickets.Ticket ticket) {
        String url = publicBase.resolve(ticket.token()).toString();
        try {
            gameThread.execute(() -> {
                player.sendMessage(InstructionText.text("Your private personal-campus link (15 minutes): ").append(Component.text(url, InstructionText.ACTION).clickEvent(ClickEvent.openUrl(url))));
                player.sendMessage("Keep it private. Refresh the page while your ZIP is being prepared.");
                if (bedrock != null && bedrock.isBedrock(player)) {
                    showBedrockDownload(player, ticket, url);
                }
            });
        } catch (RuntimeException unavailable) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "The download link could not be shown to the player.");
        }
    }

    private void showBedrockDownload(Player player, MapDownloadTickets.Ticket ticket, String url) {
        BedrockSignInQr.Panel qr = BedrockSignInQr.downloadPanel(url);
        Runnable copy = () -> {
            if (tickets.lookup(ticket.token(), Instant.now()) == null) {
                InstructionText.send(player, "This download link is no longer available. Use /download to request a new one.");
                return;
            }
            bedrock.showText(player, "Personal campus download", "Copy this private link and open it in a browser within 15 minutes.",
                    List.of(new BedrockForms.Field("url", "Download link", url, url.length())), ignored -> { }, () -> { });
        };
        if (qr == null || !bedrock.show(player, qr.title(), qr.content(), List.of("Copy download link"),
                ignored -> copy.run(), () -> { })) copy.run();
    }

    private static void deleteSnapshot(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static boolean deleteQuietly(Path directory) {
        try {
            deleteSnapshot(directory);
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private Artifact build(MapDownloadTickets.Ticket ticket, Path source, SnapshotCopy copy) {
        Path file = null;
        try {
            copy.finish();
            file = Files.createTempFile(stateDir, "prepared-map-", ".zip");
            privatePermissions(file, false);
            int copyNumber = stoneLedger.reserve(ticket.player(), ticket.fingerprint());
            var coverage = new java.util.BitSet();
            String mapDigest = new PreparedWorldArchive(source).build(file, ticket.fingerprint(), copyNumber, coverage);
            if (coverage.stream().map(site -> site % 3).distinct().count() != 3) {
                throw new IOException("Too little original campus stone remains for an identifiable download");
            }
            stoneLedger.coverage(ticket.fingerprint(), copyNumber, coverage);
            audit.append(Instant.now(), "READY", ticket.player(), ticket.fingerprint(), mapDigest, 0);
            return new Artifact(file, mapDigest);
        } catch (IOException | RuntimeException failure) {
            tickets.revoke(ticket.token());
            if (file != null) try { Files.deleteIfExists(file); } catch (IOException ignored) { }
            try { audit.append(Instant.now(), "BUILD_FAILED", ticket.player(), ticket.fingerprint(), "PENDING", 0); }
            catch (IOException auditFailure) { failure.addSuppressed(auditFailure); }
            throw new IllegalStateException("Could not prepare map copy.", failure);
        } finally {
            try { deleteSnapshot(source); } catch (IOException failure) {
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "A temporary campus snapshot requires cleanup.");
            }
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store, max-age=0");
            exchange.getResponseHeaders().set("Pragma", "no-cache");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; style-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            exchange.getResponseHeaders().set("X-Robots-Tag", "noindex, nofollow, noarchive");
            if (!"GET".equals(exchange.getRequestMethod())) { respond(exchange, 405, "Method not allowed."); return; }
            String path = exchange.getRequestURI().getRawPath();
            if (path != null && path.startsWith(ROUTE + "assets/") && exchange.getRequestURI().getRawQuery() == null
                    && DownloadPage.asset(exchange, path)) return;
            if (exchange.getRequestURI().getRawQuery() != null || path == null
                    || !path.matches("/student-map/[A-Za-z0-9_-]{43}(/archive)?")) {
                respond(exchange, 404, "Not found."); return;
            }
            String token = path.substring(ROUTE.length()).replace("/archive", "");
            MapDownloadTickets.Ticket ticket = tickets.lookup(token, Instant.now());
            if (ticket == null) {
                respond(exchange, 404, "Link unavailable or expired.");
                return;
            }
            CompletableFuture<Artifact> future;
            synchronized (this) { future = builds.get(token); }
            if (future == null || future.isCompletedExceptionally()) {
                respond(exchange, 503, "Map copy unavailable.");
                return;
            }
            if (!future.isDone()) {
                exchange.getResponseHeaders().set("Retry-After", "5");
                DownloadPage.show(exchange, 503, "Preparing your campus", "Your personal world is being saved. Check again in a moment.",
                        "Check again", ROUTE + token);
                return;
            }
            if (!path.endsWith("/archive")) {
                long minutes = Math.max(1, (java.time.Duration.between(Instant.now(), ticket.expires()).toSeconds() + 59) / 60);
                DownloadPage.show(exchange, 200, "Your campus is ready", "Keep this link private. It expires in about "
                        + minutes + (minutes == 1 ? " minute." : " minutes."), "Download your map (ZIP)", token + "/archive");
                return;
            }
            Artifact artifact = future.getNow(null);
            if (artifact == null || !Files.isRegularFile(artifact.file(), LinkOption.NOFOLLOW_LINKS)) {
                respond(exchange, 503, "Map copy unavailable."); return;
            }
            try {
                transfer(exchange, ticket, artifact);
            } catch (IOException unavailable) {
                if (!exchange.getResponseHeaders().containsKey("Content-Disposition"))
                    respond(exchange, 503, "Map copy unavailable.");
            }
        }
    }

    private void transfer(HttpExchange exchange, MapDownloadTickets.Ticket ticket, Artifact artifact) throws IOException {
        Path file = artifact.file();
        long sent = 0;
        boolean started = false;
        boolean expired = false;
        var deadline = housekeeping.schedule(exchange::close,
                Math.max(0, java.time.Duration.between(Instant.now(), ticket.expires()).toMillis()), TimeUnit.MILLISECONDS);
        synchronized (this) { inFlight.merge(file, 1, Integer::sum); }
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            if (tickets.lookup(ticket.token(), Instant.now()) == null) { respond(exchange, 404, "Link unavailable or expired."); return; }
            audit.append(Instant.now(), "STARTED", ticket.player(), ticket.fingerprint(), artifact.mapDigest(), 0);
            started = true;
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"Hill Minecraft Edition Campus.zip\"");
            exchange.sendResponseHeaders(200, Files.size(file));
            byte[] bytes = new byte[64 * 1024];
            int count;
            while ((count = input.read(bytes)) != -1) {
                if (tickets.lookup(ticket.token(), Instant.now()) == null) { expired = true; break; }
                exchange.getResponseBody().write(bytes, 0, count);
                sent += count;
            }
            if (expired) {
                audit.append(Instant.now(), "EXPIRED", ticket.player(), ticket.fingerprint(), artifact.mapDigest(), sent);
                return;
            }
            exchange.getResponseBody().flush();
            audit.append(Instant.now(), "COMPLETED", ticket.player(), ticket.fingerprint(), artifact.mapDigest(), sent);
        } catch (IOException failure) {
            if (started) {
                String outcome = Instant.now().isBefore(ticket.expires()) ? "DISCONNECTED" : "EXPIRED";
                try { audit.append(Instant.now(), outcome, ticket.player(), ticket.fingerprint(), artifact.mapDigest(), sent); }
                catch (IOException auditFailure) {
                    failure.addSuppressed(auditFailure);
                    System.getLogger(StudentMapDownloadService.class.getName()).log(System.Logger.Level.ERROR,
                            "Map transfer outcome could not be audited. Check protected transfer records and disk availability.");
                }
            }
            throw failure;
        } finally {
            deadline.cancel(false);
            synchronized (this) {
                inFlight.computeIfPresent(file, (ignored, count) -> count == 1 ? null : count - 1);
            }
        }
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        String title = text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
        DownloadPage.show(exchange, status, title, "Return to Minecraft and use <strong>/download</strong> for a private link.", null, null);
    }

    /**
     * Housekeeping thread. The service lock is only held for in-memory bookkeeping; audit records and file
     * deletions happen outside it so the game thread (which takes the same lock for prompts) never waits on the disk.
     */
    private void cleanup() {
        try {
            Instant now = Instant.now();
            tickets.purge(now);
            List<ExpiredLink> expired = collectExpiredLinks(now);
            List<String> confirmed = auditExpiredLinks(now, expired);
            CleanupPlan plan = planCleanup(confirmed);
            for (CompletableFuture<Artifact> abandoned : plan.abandoned()) {
                abandoned.thenAccept(artifact -> deleteFileQuietly(artifact.file()));
            }
            List<Path> deleted = plan.unreferenced().stream().filter(StudentMapDownloadService::deleteFileQuietly).toList();
            synchronized (this) { artifacts.removeAll(deleted); }
        } catch (RuntimeException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Download housekeeping failed: " + failure.getClass().getSimpleName());
        }
    }

    private record ExpiredLink(MapDownloadTickets.Ticket ticket, String mapDigest) { }
    private record CleanupPlan(List<CompletableFuture<Artifact>> abandoned, List<Path> unreferenced) { }

    private synchronized List<ExpiredLink> collectExpiredLinks(Instant now) {
        prompts.values().removeIf(prompt -> !now.isBefore(prompt.expires()));
        List<ExpiredLink> expired = new ArrayList<>();
        for (Map.Entry<String, MapDownloadTickets.Ticket> entry : issuedLinks.entrySet()) {
            MapDownloadTickets.Ticket ticket = entry.getValue();
            if (now.isBefore(ticket.expires())) continue;
            CompletableFuture<Artifact> future = builds.get(entry.getKey());
            Artifact artifact = future != null && future.isDone() && !future.isCompletedExceptionally() ? future.getNow(null) : null;
            expired.add(new ExpiredLink(ticket, artifact == null ? "PENDING" : artifact.mapDigest()));
        }
        return expired;
    }

    private List<String> auditExpiredLinks(Instant now, List<ExpiredLink> expired) {
        List<String> confirmed = new ArrayList<>();
        for (ExpiredLink link : expired) {
            try {
                audit.append(now, "LINK_EXPIRED", link.ticket().player(), link.ticket().fingerprint(), link.mapDigest(), 0);
                confirmed.add(link.ticket().token());
            } catch (IOException unavailable) { /* keep the link so the next pass retries the audit record */ }
        }
        return confirmed;
    }

    private synchronized CleanupPlan planCleanup(List<String> confirmedExpiredTokens) {
        confirmedExpiredTokens.forEach(issuedLinks::remove);
        Instant now = Instant.now();
        Set<Path> retained = new HashSet<>(inFlight.keySet());
        List<CompletableFuture<Artifact>> abandoned = new ArrayList<>();
        for (Map.Entry<String, CompletableFuture<Artifact>> entry : builds.entrySet()) {
            if (tickets.lookup(entry.getKey(), now) == null && !issuedLinks.containsKey(entry.getKey())) {
                abandoned.add(entry.getValue());
            } else if (entry.getValue().isDone() && !entry.getValue().isCompletedExceptionally()) {
                retained.add(entry.getValue().getNow(null).file());
            }
        }
        builds.keySet().removeIf(token -> tickets.lookup(token, now) == null && !issuedLinks.containsKey(token));
        List<Path> unreferenced = artifacts.stream().filter(file -> !retained.contains(file)).toList();
        return new CleanupPlan(abandoned, unreferenced);
    }

    private static boolean deleteFileQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        prompts.clear();
        if (bedrock != null) bedrock.close();
        if (server != null) server.stop(1);
        httpWorkers.shutdownNow();
        housekeeping.shutdownNow();
        builders.shutdownNow();
        for (CompletableFuture<Artifact> future : builds.values()) future.thenAccept(artifact -> {
            try { Files.deleteIfExists(artifact.file()); } catch (IOException ignored) { }
        });
        builds.clear();
        issuedLinks.clear();
        for (Path file : artifacts) try { Files.deleteIfExists(file); } catch (IOException ignored) { }
        artifacts.clear();
    }

    private record Artifact(Path file, String mapDigest) { }

    static void privatePermissions(Path path, boolean directory) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
