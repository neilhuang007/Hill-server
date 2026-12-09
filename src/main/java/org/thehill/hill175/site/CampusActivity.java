package org.thehill.hill175.site;

import com.sun.net.httpserver.HttpServer;
import org.thehill.hill175.monitoring.DailyCounters;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Website page-view counters plus the loopback-only staff dashboard origin that reads them with the game's counters. */
public final class CampusActivity implements AutoCloseable {
    private static final Logger logger = Logger.getLogger(CampusActivity.class.getName());
    private final Path webFile;
    private final Path gameFile;
    private DailyCounters web;
    private HttpServer admin;
    private DailyCounters.Snapshot game;
    private long lastRead;
    private boolean checkedGame;
    private boolean readFailed;

    public CampusActivity(Path webFile, Path gameFile) {
        this.webFile = webFile;
        this.gameFile = gameFile;
    }

    public void start() {
        try {
            web = new DailyCounters(webFile, logger);
        } catch (IOException exception) {
            logger.log(Level.WARNING, "Website activity tracking could not start. Campus pages remain available.", exception);
        }
    }

    public synchronized void startAdmin(Executor executor) throws IOException {
        if (admin != null) throw new IllegalStateException("Activity admin origin already started.");
        admin = HttpServer.create(new InetSocketAddress("127.0.0.1", 8793), 16);
        admin.createContext("/", exchange -> ActivityPage.serve(exchange, this));
        admin.setExecutor(executor);
        admin.start();
    }

    public void pageView(boolean tour) {
        if (web != null) web.increment(tour ? 0 : 1, tour ? 1 : 0);
    }

    String json() {
        var gameSnapshot = gameSnapshot();
        var webSnapshot = web == null ? null : web.snapshot();
        var cumulativePlayers = gameSnapshot == null ? Map.<LocalDate, Long>of() : gameSnapshot.cumulativeSecondCounts();
        var today = LocalDate.now(ZoneOffset.UTC);
        var json = new StringBuilder(9000).append("{\"gameUpdatedAt\":").append(timestamp(gameSnapshot))
                .append(",\"webUpdatedAt\":").append(timestamp(webSnapshot)).append(",\"days\":[");
        for (int ago = 89; ago >= 0; ago--) {
            LocalDate day = today.minusDays(ago);
            var players = gameSnapshot == null ? null : gameSnapshot.days().get(day);
            var views = webSnapshot == null ? null : webSnapshot.days().get(day);
            json.append("{\"date\":\"").append(day).append("\",\"joins\":").append(players == null ? null : players.first())
                    .append(",\"firstJoins\":").append(players == null ? null : players.second())
                    .append(",\"totalPlayers\":").append(cumulativePlayers.get(day))
                    .append(",\"homeViews\":").append(views == null ? null : views.first())
                    .append(",\"tourViews\":").append(views == null ? null : views.second()).append('}');
            if (ago > 0) json.append(',');
        }
        return json.append("]}").toString();
    }

    private synchronized DailyCounters.Snapshot gameSnapshot() {
        long now = System.nanoTime();
        if (!checkedGame || now - lastRead >= TimeUnit.SECONDS.toNanos(10)) {
            checkedGame = true;
            lastRead = now;
            try {
                game = DailyCounters.read(gameFile);
                readFailed = false;
            } catch (NoSuchFileException exception) {
                game = null;
            } catch (IOException exception) {
                game = null;
                if (!readFailed) logger.log(Level.WARNING, "Game activity snapshot is unreadable.", exception);
                readFailed = true;
            }
        }
        return game;
    }

    private String timestamp(DailyCounters.Snapshot snapshot) {
        return snapshot == null ? "null" : "\"" + snapshot.updatedAt() + "\"";
    }

    @Override public synchronized void close() {
        if (admin != null) admin.stop(0);
        if (web != null) web.close();
    }
}
