package org.thehill.hill175.command;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.thehill.hill175.competition.CompetitionModule;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;
import org.thehill.hill175.ui.MenuModule;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

public final class CommandModule implements CommandExecutor, TabCompleter {
    private final CompetitionModule competition;
    private final MenuModule menus;

    public CommandModule(CompetitionModule competition, MenuModule menus) {
        this.competition = competition;
        this.menus = menus;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command is only available in-game.");
            return true;
        }
        return switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "register" -> register(player, args);
            case "login" -> login(player, args);
            case "verify" -> verify(player, args);
            case "hill175", "competition" -> competitionMenu(player);
            case "hub", "lobby", "help" -> routedUtility(player, command.getName().toLowerCase(Locale.ROOT), args);
            case "rules" -> rules(player);
            case "entry" -> entry(player, args);
            case "team" -> team(player, args);
            case "camera" -> camera(player, args);
            default -> false;
        };
    }

    private boolean register(Player player, String[] args) {
        if (args.length == 2) {
            competition.register(player, args[0], args[1]);
        } else if (args.length == 3 && !competition.usesMicrosoftAuthentication()) {
            competition.register(player, args[0], args[1], args[2]);
        } else {
            player.sendMessage("Usage: /register <password> <repeatPassword>");
        }
        return true;
    }

    private boolean verify(Player player, String[] args) {
        boolean school = competition.usesMicrosoftAuthentication();
        if (args.length > 1) {
            player.sendMessage(school ? "Usage: /verify [browser-code|reset]" : "Usage: /verify [code shown in your browser]");
        } else if (school && args.length == 1 && args[0].equalsIgnoreCase("reset")) {
            competition.resetSchoolPassword(player);
        } else {
            competition.verify(player, args.length == 0 ? null : args[0]);
        }
        return true;
    }

    private boolean login(Player player, String[] args) {
        if (args.length == 0 && competition.usesMicrosoftAuthentication()) {
            competition.openSchoolPasswordForm(player);
        } else if (args.length != 1) {
            player.sendMessage("Usage: /login <password>");
        } else {
            competition.login(player, args[0]);
        }
        return true;
    }

    private boolean competitionMenu(Player player) {
        if (!competition.isAuthenticated(player)) {
            competition.sendAuthenticationInstructions(player);
            return true;
        }
        menus.openMain(player);
        return true;
    }

    private boolean routedUtility(Player player, String commandName, String[] args) {
        if (commandName.equals("help")) {
            competition.sendHelp(player);
            return true;
        }
        if (!competition.isAuthenticated(player)) {
            competition.sendAuthenticationInstructions(player);
            return true;
        }
        competition.teleportHub(player);
        return true;
    }

    private boolean rules(Player player) {
        competition.sendRules(player);
        return true;
    }

    private boolean entry(Player player, String[] args) {
        if (!competition.isAuthenticated(player)) {
            competition.sendAuthenticationInstructions(player);
            return true;
        }
        if (args.length == 0) {
            menus.openMain(player);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create" -> {
                if (args.length != 2) {
                    player.sendMessage("Usage: /entry create <journey|place|people>");
                    return true;
                }
                Category.parse(args[1]).ifPresentOrElse(
                        category -> {
                            if (category == Category.PLACE) menus.openCategory(player, category);
                            else competition.createEntry(player, category);
                        },
                        () -> player.sendMessage("Unknown category. Use journey, place, or people.")
                );
            }
            case "home" -> {
                if (!competition.home(player)) {
                    menus.openMain(player);
                }
            }
            case "list" -> menus.openMain(player);
            case "visit" -> menus.openVisits(player, 0);
            case "map" -> {
                if (competition.currentEntry(player).isPresent()) menus.openCampusMap(player);
                else menus.showBuildingMap(player);
            }
            case "website", "web" -> competition.currentEntry(player).ifPresentOrElse(
                    entry -> menus.showWebsite(player, entry), () -> menus.openMain(player));
            case "reset" -> competition.currentEntry(player)
                    .filter(entry -> entry.isMember(competition.participantKey(player)))
                    .ifPresentOrElse(
                            entry -> menus.openResetConfirmation(player, entry),
                            () -> player.sendMessage("Open one of your entries first.")
                    );
            case "delete" -> competition.currentEntry(player)
                    .filter(entry -> entry.isMember(competition.participantKey(player)))
                    .ifPresentOrElse(
                            entry -> menus.openDeleteConfirmation(player, entry),
                            () -> player.sendMessage("Open one of your entries first.")
                    );
            case "switch" -> {
                if (args.length != 2) {
                    player.sendMessage("Usage: /entry switch <journey|place|people>");
                    return true;
                }
                Category.parse(args[1]).ifPresentOrElse(
                        category -> competition.currentEntry(player)
                                .filter(entry -> entry.isMember(competition.participantKey(player)))
                                .ifPresentOrElse(entry -> menus.openCategorySwitchConfirmation(player, entry, category),
                                        () -> player.sendMessage("Open one of your entries first.")),
                        () -> player.sendMessage("Unknown category. Use journey, place, or people.")
                );
            }
            case "title" -> {
                if (args.length < 2) {
                    player.sendMessage("Usage: /entry title <project title>");
                    return true;
                }
                competition.setTitle(player, joinFrom(args, 1));
            }
            case "description", "desc" -> {
                if (args.length < 2) {
                    player.sendMessage("Usage: /entry description <short description>");
                    return true;
                }
                competition.setDescription(player, joinFrom(args, 1));
            }
            case "submit" -> competition.currentEntry(player)
                    .filter(entry -> entry.isMember(competition.participantKey(player)))
                    .ifPresentOrElse(
                            entry -> menus.openSubmitConfirmation(player, entry),
                            () -> player.sendMessage("Open one of your entries first.")
                    );
            case "unlock" -> competition.unlock(player);
            default -> {
                player.sendMessage("Use /entry [home|list|visit|map|website|reset|delete|submit|unlock].");
                player.sendMessage("/entry create|switch <journey|place|people>; /entry title <title>; /entry description <description>.");
            }
        }
        return true;
    }

    private boolean team(Player player, String[] args) {
        if (!competition.isAuthenticated(player)) {
            competition.sendAuthenticationInstructions(player);
            return true;
        }
        if (args.length == 0) {
            player.sendMessage("Team commands: /team invite <nickname>, /team accept <nickname>, /team leave");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "invite" -> {
                if (args.length != 2) {
                    player.sendMessage("Usage: /team invite <nickname>");
                } else {
                    competition.invite(player, args[1]);
                }
            }
            case "accept" -> {
                if (args.length != 2) {
                    player.sendMessage("Usage: /team accept <inviterNickname>");
                } else {
                    competition.acceptInvite(player, args[1]);
                }
            }
            case "leave" -> competition.leaveTeam(player);
            default -> player.sendMessage("Use /team invite <nickname>, /team accept <inviterNickname>, or /team leave.");
        }
        return true;
    }

    private boolean camera(Player player, String[] args) {
        if (!competition.isAuthenticated(player)) {
            competition.sendAuthenticationInstructions(player);
            return true;
        }
        if (args.length == 0) {
            menus.openCameraControls(player);
            return true;
        }
        if (args[0].equalsIgnoreCase("save")) {
            if (args.length == 1) {
                menus.openCameraControls(player);
                return true;
            }
            try {
                menus.requestCameraSave(player, Integer.parseInt(args[1]));
            } catch (NumberFormatException ignored) {
                player.sendMessage("Camera slot must be 1, 2, or 3.");
            }
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "list" -> competition.listCameras(player);
            case "preview" -> {
                if (args.length == 1) competition.previewNextCamera(player);
                else if (args.length == 2) {
                    try {
                        int slot = Integer.parseInt(args[1]);
                        competition.currentEntry(player).ifPresentOrElse(entry -> competition.previewCamera(player, entry, slot),
                                () -> player.sendMessage("Open a build before previewing a camera."));
                    } catch (NumberFormatException ignored) {
                        player.sendMessage("Camera slot must be 1, 2, or 3.");
                    }
                } else player.sendMessage("Usage: /camera preview [1-3]");
            }
            case "exit" -> competition.exitCameraPreview(player);
            case "remove" -> {
                if (args.length != 2) {
                    player.sendMessage("Usage: /camera remove <1-3>");
                    return true;
                }
                try {
                    menus.requestCameraRemove(player, Integer.parseInt(args[1]));
                } catch (NumberFormatException ignored) {
                    player.sendMessage("Camera index must be 1, 2, or 3.");
                }
            }
            default -> player.sendMessage("Use /camera [list|exit], /camera save [1-3], /camera preview [1-3], or /camera remove <1-3>.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof Player player) || args.length == 0) return List.of();
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (!List.of("entry", "team", "camera").contains(name) || !competition.isAuthenticated(player)) return List.of();
        String action = args[0].toLowerCase(Locale.ROOT);
        List<String> choices = switch (name) {
            case "entry" -> args.length == 1
                    ? List.of("create", "home", "list", "visit", "map", "website", "reset", "delete", "switch", "title", "description", "submit", "unlock")
                    : args.length == 2 && (action.equals("create") || action.equals("switch")) ? List.of("journey", "place", "people") : List.of();
            case "team" -> args.length == 1 ? List.of("invite", "accept", "leave")
                    : args.length != 2 ? List.of() : switch (action) {
                        case "invite" -> teamInviteTargets(player);
                        case "accept" -> competition.pendingInviter(player).stream().toList();
                        default -> List.of();
                    };
            case "camera" -> args.length == 1 ? List.of("save", "list", "preview", "exit", "remove")
                    : args.length == 2 ? cameraSlots(player, action) : List.of();
            default -> List.of();
        };
        return filter(args[args.length - 1], choices);
    }

    private List<String> teamInviteTargets(Player player) {
        Entry entry = competition.currentEntry(player).orElse(null);
        if (entry == null || competition.isPersonalCampus(entry) || !competition.canEditEntry(player, entry)
                || entry.members().size() >= 2) return List.of();
        String inviter = competition.participantKey(player);
        return Bukkit.getOnlinePlayers().stream()
                .filter(target -> player.canSee(target) && competition.isAuthenticated(target))
                .filter(target -> {
                    String key = competition.participantKey(target);
                    if (inviter.equals(key)) return false;
                    List<Entry> memberships = competition.entriesFor(key);
                    return memberships.size() < 2 && memberships.stream().noneMatch(existing -> existing.category() == entry.category());
                })
                .map(Player::getName).sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private List<String> cameraSlots(Player player, String action) {
        if (!List.of("save", "preview", "remove").contains(action)) return List.of();
        Entry entry = competition.currentEntry(player).orElse(null);
        if (entry == null || (!action.equals("preview") && !competition.canEditEntry(player, entry))) return List.of();
        return IntStream.rangeClosed(1, Entry.MAX_CAMERA_SLOTS)
                .filter(slot -> action.equals("save") || entry.cameraPose(slot).isPresent())
                .mapToObj(Integer::toString).toList();
    }

    private static String joinFrom(String[] args, int start) {
        return String.join(" ", Arrays.copyOfRange(args, start, args.length));
    }

    private static List<String> filter(String prefix, List<String> choices) {
        String normalized = prefix.toLowerCase(Locale.ROOT);
        return choices.stream().filter(choice -> choice.toLowerCase(Locale.ROOT).startsWith(normalized)).toList();
    }
}
