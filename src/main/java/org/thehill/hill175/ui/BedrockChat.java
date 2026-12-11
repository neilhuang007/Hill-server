package org.thehill.hill175.ui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;

/**
 * Bedrock chat cannot click Adventure click events. Every message is sent to everyone unchanged; a Bedrock
 * player additionally gets a native form with the same actions. Without Floodgate this is a safe no-op.
 */
public final class BedrockChat {
    private static final String defaultTitle = "Choose an action";
    private static final String closeLabel = "Close";
    private static final String linkInstructions =
            "Select the link, copy it (Ctrl+A then Ctrl+C, or press and hold) and open it in a web browser.";
    private static final String commandInstructions =
            "Check the command, change it if you need to, then choose Submit to run it.";
    private static final long joinWindowTicks = 100L;
    private static final long joinDelayTicks = 60L;
    private static final int fieldHeadroom = 512;
    private static final PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
    private static volatile Installed installed;

    private BedrockChat() { }

    enum Kind { run, suggest, link }

    /** One clickable part of a message. */
    record Action(Kind kind, String label, String value) { }

    private record Installed(JavaPlugin plugin, BedrockForms forms, Listener quitListener, boolean ownsForms) { }

    /** Starts Bedrock chat forms with their own form bridge. */
    public static void install(JavaPlugin plugin) {
        install(plugin, null);
    }

    /** Starts Bedrock chat forms on a bridge the caller already owns; null creates one that uninstall closes. */
    public static void install(JavaPlugin plugin, BedrockForms sharedForms) {
        Objects.requireNonNull(plugin, "plugin");
        BedrockForms forms = sharedForms == null ? new BedrockForms(plugin) : sharedForms;
        Listener quitListener = new QuitListener(forms);
        plugin.getServer().getPluginManager().registerEvents(quitListener, plugin);
        Installed previous = installed;
        installed = new Installed(plugin, forms, quitListener, sharedForms == null);
        release(previous);
    }

    public static void uninstall() {
        Installed previous = installed;
        installed = null;
        release(previous);
    }

    public static void send(Player player, Component message) {
        send(player, message, defaultTitle);
    }

    public static void send(Player player, Component message, String title) {
        send((CommandSender) player, message, title);
    }

    /** Sends the message exactly as sendMessage would, then offers a Bedrock player the same actions as a form. */
    public static void send(CommandSender sender, Component message, String title) {
        sender.sendMessage(message);
        openForm(sender, message, title, null);
    }

    /** Like {@link #send(CommandSender, Component, String)} with a short button label in place of the clicked text. */
    public static void send(CommandSender sender, Component message, String title, String buttonLabel) {
        sender.sendMessage(message);
        openForm(sender, message, title, buttonLabel);
    }

    /** Collects several messages that belong to one prompt so a single form carries all of their buttons. */
    public static Batch batch(CommandSender sender, String title) {
        return new Batch(sender, title);
    }

    public static final class Batch {
        private final CommandSender sender;
        private final String title;
        private final List<Component> lines = new ArrayList<>();
        private final List<Action> extraActions = new ArrayList<>();

        private Batch(CommandSender sender, String title) {
            this.sender = Objects.requireNonNull(sender, "sender");
            this.title = title;
        }

        /** Sends the line now, exactly as a direct sendMessage would, and remembers it for the form. */
        public Batch send(Component line) {
            sender.sendMessage(line);
            lines.add(line);
            return this;
        }

        /** Sends a plain text line now and remembers it as form text. */
        public Batch sendText(String line) {
            InstructionText.send(sender, line);
            lines.add(Component.text(line));
            return this;
        }

        /** Remembers a line as form text without sending it, for a message the caller already sent. */
        public Batch note(String line) {
            lines.add(Component.text(line));
            return this;
        }

        /** Adds a form button that has no chat counterpart, such as one action standing for many clickable lines. */
        public Batch action(String label, ClickEvent click) {
            toAction(Component.text(label).clickEvent(click)).ifPresent(extraActions::add);
            return this;
        }

        /** Opens the one Bedrock form for every line sent so far; a no-op for Java players and console. */
        public void open() {
            if (lines.isEmpty() && extraActions.isEmpty()) return;
            Component joined = Component.join(JoinConfiguration.newlines(), lines);
            List<Action> actions = new ArrayList<>(collectActions(joined));
            actions.addAll(extraActions);
            show(sender, plain.serialize(joined), actions, title);
        }
    }

    /** Public so Bukkit can register its handler; drops a form left open by a player who disconnected. */
    public static final class QuitListener implements Listener {
        private final BedrockForms forms;

        private QuitListener(BedrockForms forms) { this.forms = forms; }

        @EventHandler
        public void onQuit(PlayerQuitEvent event) { forms.clear(event.getPlayer()); }
    }

    private static void release(Installed previous) {
        if (previous == null) return;
        HandlerList.unregisterAll(previous.quitListener());
        if (previous.ownsForms()) previous.forms().close();
    }

    private static void openForm(CommandSender sender, Component message, String title, String buttonLabel) {
        List<Action> actions = collectActions(message);
        if (buttonLabel != null && !buttonLabel.isBlank()) {
            actions = actions.stream().map(action -> new Action(action.kind(), buttonLabel, action.value())).toList();
        }
        show(sender, plain.serialize(message), actions, title);
    }

    private static void show(CommandSender sender, String content, List<Action> actions, String title) {
        Installed current = installed;
        if (current == null || actions.isEmpty() || !(sender instanceof Player player)
                || !current.forms().isBedrock(player)) return;
        String formTitle = title == null || title.isBlank() ? defaultTitle : title;
        schedule(current, player, () -> showMenu(current, player, formTitle, content, actions));
    }

    /**
     * Forms are built on the main thread, and ones sent while a joining client is still loading its world are
     * dropped, so join time prompts wait a moment.
     */
    private static void schedule(Installed current, Player player, Runnable task) {
        Server server = current.plugin().getServer();
        if (!server.isPrimaryThread()) {
            server.getScheduler().runTask(current.plugin(), () -> schedule(current, player, task));
            return;
        }
        if (installed != current || !player.isOnline()) return;
        if (player.getTicksLived() >= joinWindowTicks) {
            runSafely(current, task);
            return;
        }
        server.getScheduler().runTaskLater(current.plugin(), () -> {
            if (installed == current && player.isOnline()) runSafely(current, task);
        }, joinDelayTicks);
    }

    private static void runSafely(Installed current, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException exception) {
            current.plugin().getLogger().log(Level.WARNING, "Could not open a Bedrock chat form.", exception);
        }
    }

    static List<Action> collectActions(Component root) {
        List<Action> found = new ArrayList<>();
        collect(root, found);
        return found;
    }

    private static void collect(Component component, List<Action> found) {
        toAction(component).ifPresent(found::add);
        component.children().forEach(child -> collect(child, found));
    }

    private static Optional<Action> toAction(Component component) {
        ClickEvent<?> click = component.clickEvent();
        if (click == null || !(click.payload() instanceof ClickEvent.Payload.Text payload)) return Optional.empty();
        Kind kind = kindOf(click.action());
        if (kind == null) return Optional.empty();
        String value = payload.value();
        return Optional.of(new Action(kind, labelOf(component, value), value));
    }

    private static Kind kindOf(ClickEvent.Action<?> action) {
        if (action == ClickEvent.Action.RUN_COMMAND) return Kind.run;
        if (action == ClickEvent.Action.SUGGEST_COMMAND) return Kind.suggest;
        if (action == ClickEvent.Action.OPEN_URL) return Kind.link;
        return null;
    }

    /** The visible text of the clickable part, without the square brackets chat uses to mark a button. */
    private static String labelOf(Component component, String fallback) {
        String own = component instanceof TextComponent text ? text.content().trim() : "";
        String label = own.isEmpty() ? plain.serialize(component).trim() : own;
        String unbracketed = stripBrackets(label);
        return unbracketed.isEmpty() ? fallback : unbracketed;
    }

    private static String stripBrackets(String label) {
        if (label.length() > 1 && label.startsWith("[") && label.endsWith("]")) return label.substring(1, label.length() - 1).trim();
        return label;
    }

    private static void showMenu(Installed current, Player player, String title, String content, List<Action> actions) {
        List<String> buttons = new ArrayList<>(actions.stream().map(Action::label).toList());
        buttons.add(closeLabel);
        current.forms().show(player, title, content, buttons,
                index -> choose(current, player, title, actions, index), () -> { });
    }

    private static void choose(Installed current, Player player, String title, List<Action> actions, int index) {
        if (index < 0 || index >= actions.size()) return;
        Action action = actions.get(index);
        switch (action.kind()) {
            case run -> player.performCommand(commandText(action.value()));
            case suggest -> editCommand(current, player, title, action);
            case link -> showLink(current, player, title, action);
        }
    }

    private static void editCommand(Installed current, Player player, String title, Action action) {
        String command = commandText(action.value());
        BedrockForms.Field field = new BedrockForms.Field("command", "Command", command, command.length() + fieldHeadroom);
        current.forms().showText(player, title, commandInstructions, List.of(field), values -> {
            String edited = commandText(values.get(0).trim());
            if (!edited.isBlank()) player.performCommand(edited);
        }, () -> { });
    }

    private static void showLink(Installed current, Player player, String title, Action action) {
        String url = action.value();
        BedrockForms.Field field = new BedrockForms.Field("link", "Link", url, url.length() + fieldHeadroom);
        current.forms().showText(player, title, linkInstructions, List.of(field), values -> { }, () -> { });
    }

    private static String commandText(String value) {
        return value.startsWith("/") ? value.substring(1) : value;
    }
}
