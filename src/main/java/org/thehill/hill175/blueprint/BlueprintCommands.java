package org.thehill.hill175.blueprint;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.thehill.hill175.ui.InstructionText;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class BlueprintCommands implements CommandExecutor, TabCompleter {
    private final BlueprintService service;

    BlueprintCommands(BlueprintService service) { this.service = service; }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] arguments) {
        try {
            service.requireAuthenticated(sender);
            if (command.getName().equalsIgnoreCase("review")) service.openReview(requirePlayer(sender));
            else execute(sender, arguments);
        } catch (IOException | UncheckedIOException | IllegalArgumentException | IllegalStateException | SecurityException exception) {
            InstructionText.send(sender, "Blueprint: " + exception.getMessage());
        }
        return true;
    }

    private void execute(CommandSender sender, String[] arguments) throws IOException {
        String action = arguments.length == 0 ? "menu" : arguments[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "menu" -> {
                if (sender instanceof Player player) service.visit(player);
                else help(sender);
            }
            case "visit" -> service.visit(requirePlayer(sender));
            case "send", "submit" -> service.screens().send(requirePlayer(sender));
            case "fix", "conflicts", "sync" -> service.screens().conflicts(requirePlayer(sender));
            case "cancel", "withdraw" -> sender.sendMessage(service.cancel(requirePlayer(sender))
                    ? "Your waiting request was cancelled. Your campus is unchanged." : "You have no request waiting for approval.");
            case "news", "changes" -> service.visitChanges(requirePlayer(sender), arguments.length == 1 ? null : Long.valueOf(arguments[1]));
            case "list", "history" -> list(sender, action.equals("history"));
            case "review" -> service.openReview(requirePlayer(sender));
            case "edit" -> service.startEditing(requirePlayer(sender));
            case "save" -> service.saveEdits(sender);
            case "approve" -> approve(sender, arguments);
            case "reject" -> reject(sender, arguments);
            case "backup" -> backup(sender);
            case "backups" -> showBackups(sender);
            case "help" -> help(sender);
            default -> throw new IllegalArgumentException("Unknown blueprint action. Use /blueprint help.");
        }
    }

    private void help(CommandSender sender) {
        InstructionText.send(sender, "/blueprint or /blueprint visit — explore the shared blueprint (look only). No personal campus needed.");
        InstructionText.send(sender, "/blueprint list — waiting requests; /blueprint history — past decisions as well.");
        List<String> actions = service.allowedActions(sender);
        if (actions.contains("send")) {
            InstructionText.send(sender, "/blueprint send — fly to each change: green dye sends, red dye skips, Box Corners draw your own box.");
            InstructionText.send(sender, "/blueprint fix — choose what to keep where the blueprint changed blocks you also changed.");
            InstructionText.send(sender, "/blueprint news [version] — see an applied update in your campus. Omit the number for the latest applied update.");
        }
        if (actions.contains("review")) {
            InstructionText.send(sender, "/review — fly to each waiting build on the blueprint; the hotbar has Accept and Reject. /review again stops.");
            InstructionText.send(sender, "/blueprint edit — build directly in the shared blueprint; /blueprint save (or leaving it) sends the edits to every campus.");
            InstructionText.send(sender, "Find waiting request IDs with /blueprint list. Advanced: /blueprint approve <id> confirm [keep-blueprint|use-student] or /blueprint reject <id> <reason>.");
        }
        if (actions.contains("backup")) InstructionText.send(sender, "/blueprint backup or /blueprint backups — blueprint-only recovery snapshots; no broad restore command.");
    }

    private void list(CommandSender sender, boolean history) throws IOException {
        var visible = service.repository().summaries().stream().filter(submission -> service.maySee(sender, submission))
                .filter(submission -> history || submission.status() == BlueprintRepository.Status.PENDING).limit(25).toList();
        if (visible.isEmpty()) { sender.sendMessage("No blueprint requests to show."); return; }
        boolean reviewer = service.allowedActions(sender).contains("review");
        var bedrockForm = org.thehill.hill175.ui.BedrockChat.batch(sender, "Blueprint requests");
        for (var submission : visible) {
            String line = submission.title() + " | " + submission.status() + " | " + submission.changedBlocks() + " blocks | "
                    + submission.createdAt() + (reviewer ? " | " + submission.id() : "");
            Component message = InstructionText.text(line);
            if (reviewer) message = message.clickEvent(ClickEvent.runCommand("/review"));
            sender.sendMessage(message);
            bedrockForm.note(line);
            if (submission.reason().isBlank()) continue;
            sender.sendMessage("  " + submission.reason());
            bedrockForm.note("  " + submission.reason());
        }
        if (reviewer) bedrockForm.action("Start review", ClickEvent.runCommand("/review"));
        bedrockForm.open();
    }

    private void reject(CommandSender sender, String[] arguments) throws IOException {
        if (arguments.length < 3) throw new IllegalArgumentException("Use /blueprint reject <id> <reason>. Find the request ID with /blueprint list.");
        service.reject(sender, id(arguments), String.join(" ", Arrays.copyOfRange(arguments, 2, arguments.length)));
        sender.sendMessage("Changes requested. The student keeps building and can send a new snapshot.");
    }

    private void approve(CommandSender sender, String[] arguments) throws IOException {
        service.requireReviewer(sender);
        if (arguments.length < 3 || arguments.length > 4 || !arguments[2].equals("confirm")) {
            throw new IllegalArgumentException("Inspect the request with /review and get its ID with /blueprint list. To merge, use /blueprint approve <id> confirm [keep-blueprint|use-student].");
        }
        BlueprintService.ConflictChoice choice = arguments.length == 3 ? BlueprintService.ConflictChoice.REFUSE : switch (arguments[3].toLowerCase(Locale.ROOT)) {
            case "keep-blueprint" -> BlueprintService.ConflictChoice.KEEP_BLUEPRINT;
            case "use-student" -> BlueprintService.ConflictChoice.USE_PROPOSAL;
            default -> throw new IllegalArgumentException("Choose keep-blueprint or use-student for conflicting blocks.");
        };
        service.approve(sender, id(arguments), choice);
    }

    private void backup(CommandSender sender) throws IOException {
        service.requireBackupOperator(sender);
        var started = service.captureBackup("Manual blueprint recovery snapshot");
        sender.sendMessage("Saving a blueprint recovery snapshot. The server keeps running; this can take a little while...");
        started.whenComplete((id, error) -> {
            if (error == null) { sender.sendMessage("Blueprint-only recovery snapshot saved: " + id); return; }
            Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
            sender.sendMessage("The recovery snapshot failed: " + cause.getMessage());
        });
    }

    private void showBackups(CommandSender sender) throws IOException {
        service.requireBackupOperator(sender);
        List<String> backups = service.backups().list();
        if (backups.isEmpty()) { sender.sendMessage("No blueprint recovery snapshots yet."); return; }
        backups.stream().limit(20).forEach(sender::sendMessage);
    }

    private static UUID id(String[] arguments) {
        if (arguments.length < 2) throw new IllegalArgumentException("Include the request id from /blueprint list.");
        try { return UUID.fromString(arguments[1]); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Use a request ID from /blueprint list."); }
    }

    private static Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player player) return player;
        throw new IllegalArgumentException("Use this action from Minecraft.");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] arguments) {
        if (command.getName().equalsIgnoreCase("review")) return List.of();
        List<String> allowed = service.allowedActions(sender);
        if (arguments.length == 0 || allowed.isEmpty()) return List.of();
        String action = arguments[0].toLowerCase(Locale.ROOT);
        if (arguments.length == 1) {
            return java.util.stream.Stream.concat(allowed.stream(), java.util.stream.Stream.of("list"))
                    .filter(value -> sender instanceof Player || !List.of("visit", "news", "review", "edit").contains(value))
                    .filter(value -> !value.equals("news") || allowed.contains("send"))
                    .filter(value -> value.startsWith(action)).toList();
        }
        if (arguments.length == 2 && (action.equals("news") || action.equals("changes")) && sender instanceof Player player) {
            return service.newsVersions(player, arguments[1]);
        }
        if (!allowed.contains(action) || (!action.equals("approve") && !action.equals("reject"))) return List.of();
        if (arguments.length == 2) return pendingIds(arguments[1], 25);
        if (action.equals("approve") && arguments.length <= 4 && pendingIds(arguments[1], 1).contains(arguments[1].toLowerCase(Locale.ROOT))) {
            if (arguments.length == 3 && "confirm".startsWith(arguments[2])) return List.of("confirm");
            if (arguments.length == 4 && arguments[2].equals("confirm")) {
                String prefix = arguments[3].toLowerCase(Locale.ROOT);
                return List.of("keep-blueprint", "use-student").stream().filter(value -> value.startsWith(prefix)).toList();
            }
        }
        return List.of();
    }

    private List<String> pendingIds(String prefix, int limit) {
        String normalized = prefix.toLowerCase(Locale.ROOT);
        try {
            // Repository summaries are an in-memory snapshot; full proposal files are not needed here.
            return service.repository().summaries().stream()
                    .filter(summary -> summary.status() == BlueprintRepository.Status.PENDING)
                    .map(summary -> summary.id().toString()).filter(id -> id.startsWith(normalized)).limit(limit).toList();
        } catch (IOException unavailable) {
            return List.of();
        }
    }
}
