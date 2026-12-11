package org.thehill.hill175.ui;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.world.BuildingCatalog;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The campus map for both editions, driven by one official destination list. Java players see the illustrated
 * school map with clickable numbers (offered through an optional resource pack) or, without the pack, the same
 * destinations as a paged building list. Bedrock players see one native form whose buttons are those destinations;
 * the Hill Bedrock pack draws it as a map with pins and otherwise it is an ordinary list.
 */
public final class CampusMapMenu implements Listener, AutoCloseable {
    static final Duration sessionLifetime = Duration.ofMinutes(5);
    static final Duration packLoadTimeout = Duration.ofSeconds(20);
    private final JavaPlugin plugin;
    private List<CampusMapLabels.Destination> destinations;
    private CampusMapLabels labels;
    private final CampusMapPack pack;
    private final BedrockForms bedrock;
    private final Predicate<Player> canUse;
    private final BiConsumer<Player, Selection> onSelect;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final CampusPackTracker packs = new CampusPackTracker();
    private volatile boolean isClosed;

    public CampusMapMenu(JavaPlugin plugin, String revision, BuildRegion campusBounds,
                         List<BuildingCatalog.Building> buildings, CampusMapPack pack,
                         Predicate<Player> canUse, BiConsumer<Player, Selection> onSelect,
                         Consumer<Player> onBack) {
        this.plugin = Objects.requireNonNull(plugin);
        Objects.requireNonNull(revision);
        Objects.requireNonNull(campusBounds);
        // Kept for constructor compatibility. Close now returns directly to gameplay.
        Objects.requireNonNull(onBack);
        // Only a stand in until labels(...) attaches the official list, which the plugin always does at startup.
        this.destinations = buildings.stream().sorted(Comparator.comparingInt(BuildingCatalog.Building::mapNumber)
                .thenComparing(BuildingCatalog.Building::name)).map(CampusMapLabels.Destination::fromBuilding).toList();
        this.pack = pack;
        this.bedrock = new BedrockForms(plugin);
        this.canUse = Objects.requireNonNull(canUse);
        this.onSelect = Objects.requireNonNull(onSelect);
        logOffer();
    }

    private void logOffer() {
        if (pack == null) {
            plugin.getLogger().info("No campus map resource pack is offered. Java players choose from the building list.");
            return;
        }
        plugin.getLogger().info("Campus map resource pack offered to Java players at " + pack.url()
                + " (SHA1 " + pack.sha1Hex() + ", id " + pack.id() + ").");
    }

    public void labels(CampusMapLabels value) {
        labels = Objects.requireNonNull(value);
        destinations = value.destinations();
        if (pack != null && !hasArtwork()) {
            plugin.getLogger().warning("The campus map labels do not match the offered resource pack SHA1 "
                    + pack.sha1Hex() + ". Java players will use the building list and the pack is not offered.");
        }
    }

    public void open(Player player) {
        if (!isAvailable(player)) return;
        player.closeInventory();
        openMap(player);
    }

    /**
     * Opens the map screen. Java players with the pack see the clickable image; the first open offers the pack
     * and shows a short loading notice, and the map follows automatically. Everyone else gets the building list.
     */
    private void openMap(Player player) {
        if (!isAvailable(player)) return;
        if (bedrock.isBedrock(player)) {
            openBedrockMap(player);
            return;
        }
        if (!hasArtwork()) {
            openBuildings(player, 0);
            return;
        }
        switch (packs.request(player.getUniqueId(), System.nanoTime())) {
            case showMap -> showImage(player, begin(player, View.main, 0));
            case offerAndWait -> {
                showLoading(player);
                pack.offer(player);
            }
            case keepWaiting -> showLoading(player);
            case showList -> openBuildings(player, 0);
        }
    }

    private boolean hasArtwork() { return labels != null && pack != null && labels.matchesPack(pack.sha1Hex()); }

    /** The map image with its clickable numbers, plus the list and Close buttons. Escape closes it too. */
    private void showImage(Player player, Session session) {
        DialogBase base = DialogBase.builder(Component.empty()).canCloseWithEscape(true).pause(false)
                .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE).body(List.of(labelArtwork(session))).build();
        List<ActionButton> buttons = List.of(
                button(session, new Choice(CampusMapListing.buildingListLabel, next -> openBuildings(next, 0))),
                button(session, closeChoice()));
        var type = DialogType.multiAction(buttons).columns(2).build();
        player.showDialog(Dialog.create(builder -> builder.empty().base(base).type(type)));
    }

    private DialogBody labelArtwork(Session session) {
        Component image = labels.render("full", destination -> {
            var action = callback(session, player -> selectDestination(player, destination));
            return ClickEvent.custom(action.id(), action.additions());
        });
        return DialogBody.plainMessage(image, CampusMapLabels.dialogBodyWidth);
    }

    /** A small notice shown while the pack downloads, so the player always has the building list to fall back on. */
    private void showLoading(Player player) {
        Session session = begin(player, View.loading, 0);
        DialogBase base = DialogBase.builder(text(CampusMapListing.loadingTitle)).canCloseWithEscape(true).pause(false)
                .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE)
                .body(List.of(message(CampusMapListing.loadingBody))).build();
        ActionButton list = button(session, new Choice(CampusMapListing.buildingListLabel, next -> openBuildings(next, 0)));
        player.showDialog(Dialog.create(builder -> builder.empty().base(base).type(DialogType.notice(list))));
        Bukkit.getScheduler().runTaskLater(plugin, () -> giveUpWaiting(player, session), packLoadTimeout.toSeconds() * 20);
    }

    private void giveUpWaiting(Player player, Session session) {
        if (sessions.get(player.getUniqueId()) != session || !session.canResume(System.nanoTime()) || !isAvailable(player)) return;
        openBuildings(player, 0);
    }

    /** The Bedrock form: one button per destination, then Close. Without the Hill pack it is a plain list. */
    private void openBedrockMap(Player player) {
        Session session = begin(player, View.main, 0);
        var choices = new ArrayList<Choice>();
        for (var destination : destinations) choices.add(new Choice(destination.menuLabel(), next -> selectDestination(next, destination)));
        showBedrock(player, session, BedrockForms.mapTitle, CampusMapListing.instructions, choices);
    }

    private void openBuildings(Player player, int page) {
        if (!isAvailable(player)) return;
        if (bedrock.isBedrock(player)) {
            openBedrockMap(player);
            return;
        }
        int currentPage = CampusMapListing.clampPage(page, destinations.size());
        int lastPage = CampusMapListing.lastPage(destinations.size());
        Session session = begin(player, View.buildings, currentPage);
        var choices = new ArrayList<Choice>();
        for (var destination : CampusMapListing.page(destinations, currentPage)) {
            choices.add(new Choice(destination.menuLabel(), destination.tooltip(), next -> selectDestination(next, destination)));
        }
        if (currentPage > 0) choices.add(new Choice("Previous Buildings", next -> openBuildings(next, currentPage - 1)));
        if (currentPage < lastPage) choices.add(new Choice("More Buildings", next -> openBuildings(next, currentPage + 1)));
        if (hasArtwork() && packs.canShowMap(player.getUniqueId())) choices.add(new Choice(CampusMapListing.backToMapLabel, this::openMap));
        String instructions = CampusMapListing.pageInstructions(currentPage, destinations.size());
        showJava(player, session, "Choose a Building", List.of(message(instructions)), choices);
    }

    /** The one place a destination is chosen, whichever edition or screen it came from. */
    private void selectDestination(Player player, CampusMapLabels.Destination destination) {
        if (!destination.available()) {
            player.sendMessage(text(destination.unavailableReason()));
            return;
        }
        onSelect.accept(player, destination.selection());
    }

    private Session begin(Player player, View view, int page) {
        Session session = new Session(player.getUniqueId(), view, page, System.nanoTime());
        sessions.put(player.getUniqueId(), session);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (sessions.get(player.getUniqueId()) == session) invalidate(player);
        }, sessionLifetime.toSeconds() * 20);
        return session;
    }

    private void showJava(Player player, Session session, String title, List<DialogBody> body, List<Choice> choices) {
        DialogBase base = DialogBase.builder(text(title)).canCloseWithEscape(true).pause(false)
                .afterAction(DialogBase.DialogAfterAction.WAIT_FOR_RESPONSE).body(body).build();
        List<ActionButton> buttons = new ArrayList<>(choices.stream().map(choice -> button(session, choice)).toList());
        buttons.add(button(session, closeChoice()));
        var type = DialogType.multiAction(buttons).columns(2).build();
        player.showDialog(Dialog.create(builder -> builder.empty().base(base).type(type)));
    }

    private void showBedrock(Player player, Session session, String title, String content, List<Choice> choices) {
        var options = new ArrayList<>(choices);
        options.add(closeChoice());
        boolean sent = bedrock.show(player, title, content, options.stream().map(Choice::label).toList(),
                index -> dispatch(player, session, options.get(index).action()),
                () -> dispatch(player, session, closeChoice().action()));
        if (!sent) sessions.remove(player.getUniqueId(), session);
    }

    private ActionButton button(Session session, Choice choice) {
        return ActionButton.builder(text(choice.label())).tooltip(text(choice.tooltip())).width(180)
                .action(callback(session, choice.action())).build();
    }

    private DialogAction.CustomClickAction callback(Session session, Consumer<Player> action) {
        var options = ClickCallback.Options.builder().uses(1).lifetime(sessionLifetime).build();
        return DialogAction.customClick((response, audience) -> {
            if (audience instanceof Player player) dispatch(player, session, action);
        }, options);
    }

    private Choice closeChoice() { return new Choice(CampusMapListing.closeLabel, player -> { }); }

    private void dispatch(Player player, Session session, Consumer<Player> action) {
        if (isClosed || !plugin.isEnabled()) return;
        // A pack status can arrive before this task runs. It must not replace a dialog with a queued response.
        session.markPending(player.getUniqueId());
        try {
            Bukkit.getScheduler().runTask(plugin, () -> execute(player, session, action));
        } catch (IllegalPluginAccessException exception) {
            if (!isClosed && plugin.isEnabled()) throw exception;
        }
    }

    private void execute(Player player, Session session, Consumer<Player> action) {
        if (isClosed || !player.isOnline() || plugin.getServer().getPlayer(player.getUniqueId()) != player) return;
        if (!canUse.test(player)) {
            if (sessions.get(player.getUniqueId()) == session) invalidate(player);
            return;
        }
        if (!session.claim(player.getUniqueId(), sessions.get(player.getUniqueId()), System.nanoTime(), true)) return;
        sessions.remove(player.getUniqueId(), session);
        if (!bedrock.isBedrock(player)) player.closeDialog();
        action.accept(player);
    }

    private boolean isAvailable(Player player) { return !isClosed && player != null && player.isOnline() && canUse.test(player); }
    private static Component text(String value) { return Component.text(value, NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false); }
    private static DialogBody message(String value) { return DialogBody.plainMessage(InstructionText.text(value), 380); }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        sessions.remove(id);
        packs.forget(id);
        bedrock.clear(event.getPlayer());
    }

    private void invalidate(Player player) {
        if (sessions.remove(player.getUniqueId()) == null) return;
        if (bedrock.isBedrock(player)) bedrock.clear(player);
        else player.closeDialog();
    }

    private boolean isWaitingForPack(Player player) {
        Session session = sessions.get(player.getUniqueId());
        return session != null && session.isLoading();
    }

    @EventHandler public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player) invalidate(player);
    }

    /** Unrelated commands leave a waiting map alone; this plugin's other menus replace it. */
    @EventHandler public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (isWaitingForPack(player) && !opensAnotherScreen(event.getMessage())) return;
        invalidate(player);
    }

    private boolean opensAnotherScreen(String message) {
        var command = plugin.getServer().getPluginCommand(CampusMapListing.commandRoot(message));
        return command != null && command.getPlugin() == plugin && !command.getName().equals("campus");
    }

    /** A waiting map survives teleports inside a world; arriving in another world cancels it. */
    @EventHandler public void onTeleport(PlayerTeleportEvent event) {
        if (isWaitingForPack(event.getPlayer()) && !changesWorld(event.getFrom(), event.getTo())) return;
        invalidate(event.getPlayer());
    }

    static boolean changesWorld(Location from, Location to) {
        return to != null && !Objects.equals(from.getWorld(), to.getWorld());
    }

    @EventHandler public void onPackStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        if (pack == null || !pack.id().equals(event.getID())) return;
        var change = packs.status(player.getUniqueId(), event.getStatus());
        if (change == CampusPackTracker.Change.failed) {
            plugin.getLogger().warning("Campus map resource pack " + event.getStatus() + " for " + player.getName()
                    + " from " + pack.url() + ". The building list is used until a later retry.");
        }
        if (change == CampusPackTracker.Change.none) return;
        Session current = sessions.get(player.getUniqueId());
        if (current == null || !current.canResume(System.nanoTime()) || !isAvailable(player)) return;
        if (change == CampusPackTracker.Change.loaded) openMap(player);
        else openBuildings(player, 0);
    }

    @Override public void close() {
        isClosed = true;
        for (UUID owner : sessions.keySet()) {
            Player player = plugin.getServer().getPlayer(owner);
            if (player != null && !bedrock.isBedrock(player)) player.closeDialog();
        }
        sessions.clear();
        packs.clear();
        bedrock.close();
    }

    public record Selection(BuildingCatalog.Building building, int x, int z, boolean entireCampus) { }
    private record Choice(String label, String tooltip, Consumer<Player> action) {
        private Choice(String label, Consumer<Player> action) { this(label, label, action); }
    }
    enum View { main, loading, buildings }

    static final class Session {
        final UUID owner;
        final View view;
        final int page;
        final long openedNanos;
        private boolean isConsumed;
        private volatile boolean hasPendingResponse;
        Session(UUID owner, View view, int page, long openedNanos) {
            this.owner = Objects.requireNonNull(owner);
            this.view = Objects.requireNonNull(view);
            this.page = page;
            this.openedNanos = openedNanos;
        }
        boolean isMap() { return view == View.main; }
        boolean isLoading() { return view == View.loading; }
        /** A map waiting for its pack may be replaced by the pack result, unless a button response is already queued. */
        boolean canResume(long now) { return isLoading() && !hasPendingResponse && isActive(now); }
        void markPending(UUID player) { if (owner.equals(player)) hasPendingResponse = true; }
        boolean isActive(long now) { return !isConsumed && now - openedNanos >= 0 && now - openedNanos < sessionLifetime.toNanos(); }
        boolean claim(UUID player, Session current, long now, boolean isAuthenticated) {
            if (!isAuthenticated || !owner.equals(player) || current != this || !isActive(now)) return false;
            isConsumed = true;
            return true;
        }
    }
}
