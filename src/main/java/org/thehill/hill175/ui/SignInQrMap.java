package org.thehill.hill175.ui;

import io.nayuki.qrcodegen.QrCode;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.MapId;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.competition.CompetitionModule;

import java.awt.Color;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * A held map that shows each Bedrock player's own sign-in link as a QR code. Players can scan it with a phone
 * camera. It is the fallback for players whose client did not load the Hill pack, which draws a QR code beside
 * the sign-in form. One shared map view serves everyone: its contextual renderer draws the viewer's own link.
 * Server thread only.
 */
final class SignInQrMap {
    static final String ITEM_NAME = "Sign-in QR code";
    static final String ITEM_LORE = "Scan with your phone camera to sign in.";
    private static final int CANVAS_SIZE = 128;
    private static final int QUIET_ZONE = 2;
    private static final int HOTBAR_SLOTS = 9;

    private record Painted(MapCanvas canvas, String url) { }

    private final JavaPlugin plugin;
    private final CompetitionModule competition;
    /** The link each player's map shows. A player without an entry sees a blank map. */
    private final Map<UUID, String> urls = new ConcurrentHashMap<>();
    /** What each player's canvas currently shows, so it is redrawn only when the link or the canvas changes. */
    private final Map<UUID, Painted> painted = new ConcurrentHashMap<>();
    private MapView mapView;

    SignInQrMap(JavaPlugin plugin, CompetitionModule competition) {
        this.plugin = plugin;
        this.competition = competition;
    }

    boolean isMap(ItemStack item) {
        return competition.isCompetitionItem(item, CompetitionModule.SIGN_IN_QR_ITEM_ID);
    }

    /**
     * Shows this link on the player's map. A map is added only if the player has none: into the held hotbar slot when
     * it is empty, otherwise into the first empty hotbar slot, which is then selected. Items are never overwritten.
     */
    void give(Player player, String url) {
        urls.put(player.getUniqueId(), url);
        if (hasMap(player.getInventory())) return;
        int slot = placementSlot(player.getInventory());
        if (slot < 0) return;
        try {
            player.getInventory().setItem(slot, mapItem(player));
            player.getInventory().setHeldItemSlot(slot);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not give a sign-in QR map.", exception);
        }
    }

    /** Removes every sign-in map the player carries, found by its marker rather than by slot. */
    void remove(Player player) {
        urls.remove(player.getUniqueId());
        painted.remove(player.getUniqueId());
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isMap(inventory.getItem(slot))) inventory.setItem(slot, null);
        }
        if (isMap(player.getItemOnCursor())) player.setItemOnCursor(null);
    }

    void removeAll() {
        plugin.getServer().getOnlinePlayers().forEach(this::remove);
        urls.clear();
        painted.clear();
    }

    private boolean hasMap(PlayerInventory inventory) {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isMap(inventory.getItem(slot))) return true;
        }
        return false;
    }

    private static int placementSlot(PlayerInventory inventory) {
        int held = inventory.getHeldItemSlot();
        if (isEmpty(inventory.getItem(held))) return held;
        for (int slot = 0; slot < HOTBAR_SLOTS; slot++) {
            if (isEmpty(inventory.getItem(slot))) return slot;
        }
        return -1;
    }

    private static boolean isEmpty(ItemStack item) {
        return item == null || item.getType().isAir();
    }

    private ItemStack mapItem(Player player) {
        ItemStack item = new ItemStack(Material.FILLED_MAP);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(ITEM_NAME, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(Component.text(ITEM_LORE, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        competition.markCompetitionItem(meta, CompetitionModule.SIGN_IN_QR_ITEM_ID);
        item.setItemMeta(meta);
        item.setData(DataComponentTypes.MAP_ID, MapId.mapId(sharedView(player).getId()));
        return item;
    }

    /** The one map view every sign-in map points at. It lives in the sign-in lobby's world, or the player's own world. */
    private MapView sharedView(Player player) {
        if (mapView != null) return mapView;
        World lobby = competition.authenticationWorld();
        MapView view = plugin.getServer().createMap(lobby != null ? lobby : player.getWorld());
        view.setTrackingPosition(false);
        view.setUnlimitedTracking(false);
        view.setLocked(true);
        for (MapRenderer renderer : List.copyOf(view.getRenderers())) view.removeRenderer(renderer);
        view.addRenderer(new ViewerRenderer());
        mapView = view;
        return view;
    }

    private final class ViewerRenderer extends MapRenderer {
        private ViewerRenderer() {
            super(true);
        }

        @Override
        public void render(MapView view, MapCanvas canvas, Player player) {
            UUID playerId = player.getUniqueId();
            String url = urls.get(playerId);
            Painted previous = painted.get(playerId);
            if (previous != null && previous.canvas() == canvas && Objects.equals(previous.url(), url)) return;
            paint(canvas, encode(url));
            painted.put(playerId, new Painted(canvas, url));
        }
    }

    /** The QR code for this link, or null when there is no link or it is too long to draw with whole pixels. */
    private QrCode encode(String url) {
        if (url == null || url.isEmpty()) return null;
        QrCode code = tryEncode(url);
        if (code != null && code.size + 2 * QUIET_ZONE <= CANVAS_SIZE) return code;
        plugin.getLogger().warning("A sign-in link is too long to show as a QR code on a map.");
        return null;
    }

    /** Low error correction is boosted by the encoder as far as the chosen size allows. Null when it cannot fit at all. */
    private static QrCode tryEncode(String url) {
        try {
            return QrCode.encodeText(url, QrCode.Ecc.LOW);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /** Fills the whole canvas white, then draws the code in black when there is one. */
    static void paint(MapCanvas canvas, QrCode code) {
        int[] modules = code == null ? null : moduleLookup(code.size);
        for (int y = 0; y < CANVAS_SIZE; y++) {
            for (int x = 0; x < CANVAS_SIZE; x++) {
                boolean isBlack = modules != null && code.getModule(modules[x], modules[y]);
                canvas.setPixelColor(x, y, isBlack ? Color.BLACK : Color.WHITE);
            }
        }
    }

    /**
     * For each canvas pixel along one axis, the module it shows (negative or past the code is white quiet zone).
     * Codes up to 64 modules wide, with the quiet zone, use a whole-number pixel scale and sit in the centre.
     * Larger codes map each pixel with floor(pixel * span / 128) - quiet zone, giving uneven 1 to 2 pixel modules.
     */
    static int[] moduleLookup(int codeSize) {
        int span = codeSize + 2 * QUIET_ZONE;
        int[] lookup = new int[CANVAS_SIZE];
        boolean isScaled = span <= CANVAS_SIZE / 2;
        int scale = isScaled ? CANVAS_SIZE / span : 1;
        int offset = isScaled ? (CANVAS_SIZE - scale * span) / 2 : 0;
        for (int pixel = 0; pixel < CANVAS_SIZE; pixel++) {
            int cell = isScaled ? Math.floorDiv(pixel - offset, scale) : pixel * span / CANVAS_SIZE;
            lookup[pixel] = cell - QUIET_ZONE;
        }
        return lookup;
    }
}
