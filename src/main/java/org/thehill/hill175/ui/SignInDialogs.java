package org.thehill.hill175.ui;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.thehill.hill175.auth.SsoPlayerSessions;
import org.thehill.hill175.auth.SsoPlayerSessions.Prompt;
import org.thehill.hill175.auth.SsoPlayerSessions.Step;
import org.thehill.hill175.competition.CompetitionModule;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The school sign-in popup, with the same steps and wording for both editions: a Paper dialog for Java players
 * and a native form for Bedrock players. The popup stays up while the player uses the browser, and the server
 * closes or replaces it. Server thread only.
 */
final class SignInDialogs {
    static final String TITLE = "Hill School Sign In";
    private static final String COPY_LINK_LABEL = "Copy sign-in link";
    private static final int LOGIN_PASSWORD_LENGTH = 128;
    private static final int BODY_WIDTH = 320;
    private static final int CONTROL_WIDTH = 300;
    private static final int LINK_EXTRA_LENGTH = 512;
    private static final long LINK_REOPEN_TICKS = 4L;
    private static final ClickCallback.Options CLICK_OPTIONS = ClickCallback.Options.builder()
            .uses(ClickCallback.UNLIMITED_USES).lifetime(Duration.ofMinutes(10)).build();

    private final JavaPlugin plugin;
    private final BedrockForms forms;
    private final CompetitionModule competition;
    private final Predicate<Player> allowed;
    private final Consumer<Player> adminForm;
    private final BiConsumer<Player, String> submitAdminPassword;
    private final SignInQrMap qrMap;
    /** The popup each player is meant to be looking at. Replies from an older popup are ignored. */
    private final Map<UUID, Object> current = new HashMap<>();
    private final Map<UUID, String> pendingNotices = new HashMap<>();

    SignInDialogs(JavaPlugin plugin, BedrockForms forms, CompetitionModule competition,
                  Predicate<Player> allowed, Consumer<Player> adminForm, BiConsumer<Player, String> submitAdminPassword) {
        this.plugin = plugin;
        this.forms = forms;
        this.competition = competition;
        this.allowed = allowed;
        this.adminForm = adminForm;
        this.submitAdminPassword = submitAdminPassword;
        this.qrMap = new SignInQrMap(plugin, competition);
    }

    /** True for the held sign-in QR map, which the lobby treats like an empty hand when right-clicked. */
    boolean isQrMap(ItemStack item) {
        return qrMap.isMap(item);
    }

    /** Shows the popup for the player's current school sign-in step. Nothing opens if no link is ready yet. */
    void open(Player player) {
        String extraNotice = pendingNotices.remove(player.getUniqueId());
        Optional<Prompt> prompt = competition.schoolSignInPrompt(player);
        if (prompt.isEmpty()) {
            qrMap.remove(player);
            return;
        }
        Prompt data = prompt.get();
        String notice = joinNotices(extraNotice, data.notice());
        Object token = new Object();
        current.put(player.getUniqueId(), token);
        if (forms.isBedrock(player)) showBedrock(player, data, notice, token);
        else showJava(player, data, notice, token);
    }

    void openWithNotice(Player player, String notice) {
        pendingNotices.put(player.getUniqueId(), notice);
        open(player);
    }

    /** Closes the popup on whichever edition opened it, so nothing stale is left on the screen. */
    void close(Player player) {
        current.remove(player.getUniqueId());
        pendingNotices.remove(player.getUniqueId());
        qrMap.remove(player);
        if (forms.isBedrock(player)) forms.clear(player);
        else player.closeDialog();
    }

    /** Drops everything remembered for a player who left or is taking another sign-in path, including the QR map. */
    void forget(Player player) {
        current.remove(player.getUniqueId());
        pendingNotices.remove(player.getUniqueId());
        qrMap.remove(player);
    }

    /** Takes every sign-in QR map back from online players when the plugin stops. */
    void shutdown() {
        qrMap.removeAll();
    }

    private static String joinNotices(String first, String second) {
        if (first == null || first.isBlank()) return second;
        if (second == null || second.isBlank()) return first;
        return first + " " + second;
    }

    private void respond(Player player, Step step, Object token, Runnable action) {
        if (!plugin.isEnabled()) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (canRespond(player, step, token)) action.run();
        });
    }

    private boolean canRespond(Player player, Step step, Object token) {
        return current.get(player.getUniqueId()) == token && player.isOnline()
                && plugin.getServer().getPlayer(player.getUniqueId()) == player
                && !competition.isAuthenticated(player) && allowed.test(player)
                && competition.schoolSignInStep(player) == step;
    }

    private static String cleanText(String value, int maxLength) {
        if (value == null || value.length() > maxLength || value.chars().anyMatch(Character::isISOControl)) return "";
        return value;
    }

    // Java dialog

    private void showJava(Player player, Prompt prompt, String notice, Object token) {
        DialogBase base = DialogBase.builder(Component.text(TITLE)).canCloseWithEscape(true).pause(false)
                .afterAction(DialogBase.DialogAfterAction.NONE)
                .body(javaBody(prompt, notice)).inputs(javaInputs(prompt)).build();
        List<ActionButton> buttons = javaButtons(player, prompt, token);
        player.showDialog(Dialog.create(builder -> builder.empty().base(base)
                .type(DialogType.multiAction(buttons).columns(1).build())));
    }

    private static List<DialogBody> javaBody(Prompt prompt, String notice) {
        List<DialogBody> body = new ArrayList<>();
        if (notice != null && !notice.isBlank()) body.add(line(InstructionText.text(notice, NamedTextColor.YELLOW)));
        for (String text : instructions(prompt)) body.add(line(InstructionText.text(text)));
        return body;
    }

    private static DialogBody line(Component text) {
        return DialogBody.plainMessage(text, BODY_WIDTH);
    }

    /** Short numbered steps, shared by both editions. */
    private static List<String> instructions(Prompt prompt) {
        return switch (prompt.step()) {
            case VERIFY_SCHOOL -> verifyInstructions(prompt);
            case CREATE_PASSWORD -> List.of("Choose a password for this Minecraft server.",
                    "Do not use your Hill or Microsoft password.",
                    "Use 8 to " + SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH + " characters with no spaces.");
            case ADMIN_UNLOCK -> List.of("Enter the administrator password to start personal password setup for this account.");
            case LOGIN -> prompt.administrator() ? List.of("Enter your personal server password to sign in as an administrator.")
                    : List.of("Welcome back. Enter your server password.", "Forgot it? Choose Forgot password.");
        };
    }

    private static List<String> verifyInstructions(Prompt prompt) {
        List<String> lines = new ArrayList<>();
        if (prompt.resetting()) lines.add("Verify your Hill account to choose a new server password.");
        lines.add("1. Choose Open sign-in page and sign in with your Hill Microsoft account.");
        lines.add(verificationFinish(prompt, 2));
        return lines;
    }

    private static String verificationFinish(Prompt prompt, int step) {
        if (prompt.linkOnlyPreview()) return "This preview stops at Microsoft. It does not sign you in to Minecraft.";
        return step + (prompt.resetting() ? ". Return to Minecraft to choose your server password."
                : ". Return to Minecraft. Sign-in finishes automatically.");
    }

    private static List<DialogInput> javaInputs(Prompt prompt) {
        return switch (prompt.step()) {
            case VERIFY_SCHOOL -> List.of();
            case ADMIN_UNLOCK -> List.of(textInput("password", "Administrator password", LOGIN_PASSWORD_LENGTH));
            case CREATE_PASSWORD -> List.of(textInput("password", "Password", SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH),
                    textInput("repeat", "Repeat password", SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH));
            case LOGIN -> List.of(textInput("password", "Password", LOGIN_PASSWORD_LENGTH));
        };
    }

    private static DialogInput textInput(String name, String label, int maxLength) {
        return DialogInput.text(name, Component.text(label)).maxLength(maxLength).width(CONTROL_WIDTH).build();
    }

    private List<ActionButton> javaButtons(Player player, Prompt prompt, Object token) {
        List<ActionButton> buttons = new ArrayList<>();
        Step step = prompt.step();
        switch (step) {
            case ADMIN_UNLOCK -> buttons.add(button("Continue", onClick(player, step, token, view -> {
                String password = cleanText(view.getText("password"), LOGIN_PASSWORD_LENGTH);
                return () -> submitAdminPassword.accept(player, password);
            })));
            case VERIFY_SCHOOL -> buttons.add(button("Open sign-in page",
                    DialogAction.staticAction(ClickEvent.openUrl(prompt.url()))));
            case CREATE_PASSWORD -> buttons.add(button("Save password", onClick(player, step, token, view -> {
                String password = cleanText(view.getText("password"), SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH);
                String repeat = cleanText(view.getText("repeat"), SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH);
                return () -> competition.register(player, password, repeat);
            })));
            case LOGIN -> {
                buttons.add(button("Sign in with server password", onClick(player, step, token, view -> {
                    String password = cleanText(view.getText("password"), LOGIN_PASSWORD_LENGTH);
                    return () -> competition.login(player, password);
                })));
                if (!prompt.administrator() && !plugin.getConfig().getBoolean("authentication.offline-java-passwords")) {
                    buttons.add(button(prompt.linkOnlyPreview() ? "Preview Microsoft sign-in" : "Sign in with Microsoft",
                            onClick(player, step, token, view -> () -> competition.verify(player))));
                }
                if (!prompt.administrator()) buttons.add(button("Forgot password", onClick(player, step, token, view -> () -> competition.resetSchoolPassword(player))));
            }
        }
        if (!prompt.administrator()) buttons.add(button("Administrator", onClick(player, step, token, view -> () -> adminForm.accept(player))));
        return buttons;
    }

    private static ActionButton button(String label, DialogAction action) {
        return ActionButton.builder(Component.text(label)).width(CONTROL_WIDTH).action(action).build();
    }

    /** Reads the typed values right away, then runs the returned action on the server thread if the popup is current. */
    private DialogAction onClick(Player player, Step step, Object token, Function<DialogResponseView, Runnable> read) {
        return DialogAction.customClick((response, audience) -> {
            if (audience == player) respond(player, step, token, read.apply(response));
        }, CLICK_OPTIONS);
    }

    // Bedrock form

    private void showBedrock(Player player, Prompt prompt, String notice, Object token) {
        updateQrMap(player, prompt);
        boolean shown = prompt.step() == Step.VERIFY_SCHOOL
                ? showBedrockQr(player, prompt, notice, token)
                : showBedrockFields(player, prompt, bedrockContent(prompt, notice), token);
        if (!shown) current.remove(player.getUniqueId(), token);
    }

    private boolean showBedrockQr(Player player, Prompt prompt, String notice, Object token) {
        BedrockSignInQr.Panel panel = BedrockSignInQr.panel(prompt.url());
        if (panel == null) return showBedrockFields(player, prompt, bedrockContent(prompt, notice), token);
        if (notice != null && !notice.isBlank()) player.sendMessage(InstructionText.text(notice, NamedTextColor.YELLOW));
        return forms.show(player, panel.title(), panel.content(), List.of(COPY_LINK_LABEL),
                index -> respond(player, prompt.step(), token, () -> showBedrockCopy(player, prompt, token)),
                () -> closed(player, prompt, token));
    }

    /** The plain form with the link in a text field. Submitting it goes back to the QR form. */
    private void showBedrockCopy(Player player, Prompt prompt, Object token) {
        if (!showBedrockFields(player, prompt, bedrockContent(prompt, null), token)) {
            current.remove(player.getUniqueId(), token);
        }
    }

    private boolean showBedrockFields(Player player, Prompt prompt, String content, Object token) {
        return forms.showText(player, TITLE, content, bedrockFields(prompt),
                values -> respond(player, prompt.step(), token, () -> bedrockSubmitted(player, prompt, token, values)),
                () -> closed(player, prompt, token));
    }

    /** The link step carries the sign-in link on a held map too. Any other step takes the map back. */
    private void updateQrMap(Player player, Prompt prompt) {
        if (prompt.step() == Step.VERIFY_SCHOOL && prompt.url() != null) qrMap.give(player, prompt.url());
        else qrMap.remove(player);
    }

    private static String bedrockContent(Prompt prompt, String notice) {
        StringBuilder content = new StringBuilder();
        if (notice != null && !notice.isBlank()) content.append(notice).append("\n\n");
        switch (prompt.step()) {
            case VERIFY_SCHOOL -> content.append(bedrockVerifySteps(prompt));
            case ADMIN_UNLOCK, CREATE_PASSWORD -> content.append(String.join("\n", instructions(prompt)));
            case LOGIN -> {
                if (prompt.administrator()) content.append("Enter your personal server password to sign in as an administrator.");
                else content.append("Welcome back. Enter your server password.\n")
                    .append(prompt.linkOnlyPreview() ? "To preview Microsoft sign-in, close this and type /verify."
                            : "To sign in with Microsoft, close this and type /verify.")
                    .append("\nForgot your server password? Type /verify reset.");
            }
        }
        return content.toString();
    }

    private static String bedrockVerifySteps(Prompt prompt) {
        List<String> lines = new ArrayList<>();
        if (prompt.resetting()) lines.add("Verify your Hill account to choose a new server password.");
        lines.add("1. Select the sign-in link below and copy it.");
        lines.add("2. Open it in a web browser and sign in with your Hill Microsoft account.");
        lines.add(verificationFinish(prompt, 3));
        return String.join("\n", lines);
    }

    private static List<BedrockForms.Field> bedrockFields(Prompt prompt) {
        return switch (prompt.step()) {
            case ADMIN_UNLOCK -> List.of(new BedrockForms.Field("password", "Administrator password", "", LOGIN_PASSWORD_LENGTH));
            case VERIFY_SCHOOL -> List.of(new BedrockForms.Field("link", "Sign-in link", prompt.url(),
                    prompt.url().length() + LINK_EXTRA_LENGTH));
            case CREATE_PASSWORD -> List.of(
                    new BedrockForms.Field("password", "Password", "", SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH),
                    new BedrockForms.Field("repeat", "Repeat password", "", SsoPlayerSessions.MAX_NEW_PASSWORD_LENGTH));
            case LOGIN -> List.of(new BedrockForms.Field("password", "Password", "", LOGIN_PASSWORD_LENGTH));
        };
    }

    private void bedrockSubmitted(Player player, Prompt prompt, Object token, List<String> values) {
        switch (prompt.step()) {
            case ADMIN_UNLOCK -> submitAdminPassword.accept(player, values.get(0));
            case VERIFY_SCHOOL -> reopenBedrockLink(player, token);
            case CREATE_PASSWORD -> competition.register(player, values.get(0), values.get(1));
            case LOGIN -> competition.login(player, values.get(0));
        }
    }

    /** Submitting the copyable link is not a sign-in action. Show it again only if this step is still current. */
    private void reopenBedrockLink(Player player, Object token) {
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (canRespond(player, Step.VERIFY_SCHOOL, token)) open(player);
        }, LINK_REOPEN_TICKS);
    }

    private void closed(Player player, Prompt prompt, Object token) {
        if (!canRespond(player, prompt.step(), token)) return;
        current.remove(player.getUniqueId(), token);
        Component reminder = Component.text(switch (prompt.step()) {
            case ADMIN_UNLOCK -> "Type /admin to open administrator setup.";
            case VERIFY_SCHOOL -> "Type /verify to show the sign in link again.";
            case CREATE_PASSWORD -> "Type /hillmenu to open the password setup form again.";
            case LOGIN -> prompt.administrator() ? "Type /login to enter your personal server password." : "Type /login for the password form, or /verify for Microsoft.";
        }, NamedTextColor.YELLOW);
        player.sendActionBar(reminder);
        player.sendMessage(reminder);
    }
}
