package org.thehill.hill175.ui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Inline emphasis for Hill's instructions. Formatting is visual only and never creates chat actions. */
public final class InstructionText {
    public static final TextColor BODY = TextColor.color(0x858585);
    public static final NamedTextColor ACTION = NamedTextColor.AQUA;
    public static final NamedTextColor VALUE = NamedTextColor.YELLOW;

    private static final String SUBCOMMAND = "accept|again|approve|areas|backup|backups|ban|cancel|create|decline|delete"
            + "|description|edit|exit|fix|give|go|help|here|history|home|info|invite|join|kick|leave|list|map|mute|news"
            + "|parkour|play|preview|recent|reject|remove|reset|restore|revoke|role|save|send|staff|start|submit|switch"
            + "|take|title|unban|undo|unlock|unmute|visit|whoami|tnt_run|tnt_jump|block_party|spleef|f1_boats";
    private static final String ARGUMENT = "<[^<>\\n]+>|\\[[^\\[\\]\\n]+\\]|(?:confirm|" + SUBCOMMAND + ")(?:\\|[a-z_]+)*\\b";
    private static final String COMMAND = "(?<![\\w/:])//?[a-z][a-z0-9_]*(?:[ ]+(?:" + ARGUMENT + "))*";
    private static final String CONTROL = "\\b(?:right[ -]click|left[ -]click|Ctrl\\+[AC]|press Tab|Leave Queue"
            + "|Back to checkpoint|Capture Camera View|Exit Camera Preview|Competition Compass|Entry Controls"
            + "|Hill Menu|Open Sign In Menu|Campus Map|My Campus|Send My Build|Choose What to Keep|Accept & Join|Box Corners?"
            + "|Keep Mine|Use Blueprint's|Confirm Restore|Cancel Preview|Copy sign-in link|Copy download link|Open sign-in page|Hill Microsoft account|server password"
            + "|clock|compass|emerald|gold plates|sparks|DRS|BOOST|a number or a name|look[ -]only|read[ -]only|currently unavailable)\\b";
    private static final String NUMBER = "(?<![\\w/])(?:#?\\d+(?:(?:[:./]| to |-)\\d+)*(?:s|×|%)?"
            + "|(?:one|two|three|four|five|six|ten)(?= (?:players?|people|entries|minutes?|tries|submission views)\\b))(?!\\w)";
    private static final Pattern DETAILS = Pattern.compile("(?<action>https?://[^\\s<>]+|" + COMMAND + "|" + CONTROL
            + ")|(?<value>" + NUMBER + ")", Pattern.CASE_INSENSITIVE);

    private InstructionText() {}

    public static Component action(String text) { return Component.text(text, ACTION, TextDecoration.BOLD); }

    public static Component value(String text) { return Component.text(text, VALUE, TextDecoration.BOLD); }

    public static Component text(String line) { return text(line, null); }

    /** Preserve the caller's status color on ordinary notices. Give mixed instructions a neutral reading color. */
    public static Component text(String line, TextColor fallback) {
        Matcher matches = DETAILS.matcher(line);
        if (!matches.find()) return Component.text(line, fallback);
        var result = Component.text().color(fallback == NamedTextColor.RED ? fallback : BODY);
        int end = 0;
        do {
            if (end < matches.start()) result.append(Component.text(line.substring(end, matches.start())));
            result.append(matches.start("value") >= 0 ? value(matches.group()) : action(matches.group()));
            end = matches.end();
        } while (matches.find());
        if (end < line.length()) result.append(Component.text(line.substring(end)));
        return result.build();
    }

    /** Console help stays plain. Only messages with emphasized spans need the component overload. */
    public static void send(CommandSender sender, String line) {
        if (sender instanceof Player) {
            Component message = text(line);
            if (!message.children().isEmpty()) {
                sender.sendMessage(message);
                return;
            }
        }
        sender.sendMessage(line);
    }

    /** Native Bedrock forms use legacy colors. Their light buttons need a darker palette than their body panel. */
    static String bedrock(String line, boolean button) {
        // Packed QR forms encode pixels at fixed offsets. The visible suffix is styled before encoding.
        if (line.indexOf('§') >= 0) return line;
        Matcher matches = DETAILS.matcher(line);
        if (!matches.find()) return button ? "§8" + line : line;
        String body = button ? "§8" : "§7";
        String action = button ? "§1" : "§b";
        String value = button ? "§4" : "§e";
        StringBuilder result = new StringBuilder(body);
        int end = 0;
        do {
            result.append(line, end, matches.start()).append(matches.start("value") >= 0 ? value : action)
                    .append("§l").append(matches.group()).append("§r").append(body);
            end = matches.end();
        } while (matches.find());
        return result.append(line, end, line.length()).append("§r").toString();
    }
}
