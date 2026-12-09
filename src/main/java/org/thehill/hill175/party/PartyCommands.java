package org.thehill.hill175.party;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;

import java.util.List;
import java.util.Locale;

public final class PartyCommands {
    private static final List<String> ACTIONS = List.of("home", "invite", "accept", "decline", "join", "visit",
            "leave", "remove", "revoke");
    private static final String PARTY_DESCRIPTION = "Open personal campus invitations and guest controls";
    private static final String INVITE_DESCRIPTION = "Invite a friend to build in your campus";

    private PartyCommands() {}

    public static void register(Commands commands, PartyService parties) {
        if (parties == null) {
            BasicCommand disabled = (source, args) -> source.getSender().sendMessage("Personal campuses are disabled on this server.");
            commands.register("party", PARTY_DESCRIPTION, disabled);
            commands.register("invite", INVITE_DESCRIPTION, disabled);
            return;
        }

        var party = Commands.literal("party");
        var executeParty = executor(parties, false);
        party.executes(executeParty);
        for (String action : ACTIONS) {
            var subcommand = Commands.literal(action).executes(executeParty);
            if (action.equals("invite")) {
                subcommand.then(invitee(parties, executeParty));
            } else if (!action.equals("home")) {
                subcommand.then(Commands.argument("name", StringArgumentType.greedyString())
                        .suggests(suggestions(parties, action)).executes(executeParty));
            }
            party.then(subcommand);
        }
        // The shorthand also accepts the original case insensitive actions and multiword owner names.
        party.then(Commands.argument("player", StringArgumentType.greedyString())
                .suggests((context, builder) -> {
                    parties.suggestedNames(context.getSource().getSender(), "invite", builder.getRemaining()).stream()
                            .filter(name -> !ACTIONS.contains(name.toLowerCase(Locale.ROOT))).forEach(builder::suggest);
                    return builder.buildFuture();
                }).executes(executeParty));
        commands.register(party.build(), PARTY_DESCRIPTION);

        var executeInvite = executor(parties, true);
        commands.register(Commands.literal("invite").executes(executeInvite)
                .then(invitee(parties, executeInvite)).build(), INVITE_DESCRIPTION);
    }

    private static RequiredArgumentBuilder<CommandSourceStack, ?> invitee(PartyService parties, Command<CommandSourceStack> execute) {
        // Geyser translates a profile argument into Bedrock's player target picker.
        return Commands.argument("player", ArgumentTypes.playerProfiles()).suggests(suggestions(parties, "invite")).executes(execute);
    }

    private static SuggestionProvider<CommandSourceStack> suggestions(PartyService parties, String action) {
        return (context, builder) -> {
            parties.suggestedNames(context.getSource().getSender(), action, builder.getRemaining()).forEach(builder::suggest);
            return builder.buildFuture();
        };
    }

    private static Command<CommandSourceStack> executor(PartyService parties, boolean inviteShortcut) {
        return context -> {
            // Pass literal names to the same exact online player lookup used by the Friends menu.
            // Resolving the profile argument here would also accept selectors and offline profiles.
            int afterCommand = context.getNodes().getFirst().getRange().getEnd();
            String arguments = context.getInput().substring(afterCommand).strip();
            parties.execute(context.getSource().getSender(), inviteShortcut,
                    arguments.isEmpty() ? new String[0] : arguments.split(" +"));
            return Command.SINGLE_SUCCESS;
        };
    }
}
