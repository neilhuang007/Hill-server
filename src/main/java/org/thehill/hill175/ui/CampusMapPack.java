package org.thehill.hill175.ui;

import org.bukkit.entity.Player;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Optional server supplied imagery, with a content identified client cache key. */
public final class CampusMapPack {
    private final byte[] sha1;
    private final UUID id;
    private final String url;

    public CampusMapPack(Path assetDirectory, String baseUrl) throws IOException {
        this(assetDirectory, baseUrl, "");
    }

    public CampusMapPack(Path assetDirectory, String baseUrl, String gameBindAddress) throws IOException {
        Objects.requireNonNull(assetDirectory);
        URI base = URI.create(Objects.requireNonNull(baseUrl));
        if (!isAllowedBase(base, gameBindAddress)) throw new IllegalArgumentException("Campus pack requires HTTPS, loopback, or the game's bound private LAN address.");
        Path file = assetDirectory.resolve("campus-pack.zip");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 8 * 1024 * 1024) {
            throw new IOException("Prepare campus-pack.zip in the campus asset directory first.");
        }
        if (!file.toRealPath().getParent().equals(assetDirectory.toRealPath())) throw new IOException("Campus pack escaped the asset directory.");
        sha1 = sha1(Files.readAllBytes(file));
        id = UUID.nameUUIDFromBytes(sha1);
        url = baseUrl.replaceAll("/+$", "") + "/campus-pack.zip";
    }

    private static boolean isAllowedBase(URI base, String gameBindAddress) {
        if (base.getHost() == null || base.getUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null) return false;
        if (base.getPort() == 0 || base.getPort() > 65535) return false;
        if (base.getPath() != null && !base.getPath().isEmpty() && !base.getPath().equals("/")) return false;
        if ("https".equals(base.getScheme())) return true;
        if (!"http".equals(base.getScheme())) return false;
        String host = base.getHost();
        if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]")) return true;
        if (!host.equals(gameBindAddress)) return false;
        try { return Inet4Address.ofLiteral(host).isSiteLocalAddress(); }
        catch (IllegalArgumentException invalidAddress) { return false; }
    }

    private static byte[] sha1(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-1").digest(bytes); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("SHA1 is unavailable.", exception); }
    }

    public UUID id() { return id; }
    public String url() { return url; }
    public String sha1Hex() { return HexFormat.of().formatHex(sha1); }
    public void offer(Player player) {
        player.addResourcePack(id, url, sha1.clone(), "Show the illustrated Hill school map. Numbered building choices also work without this pack.", false);
    }
}
