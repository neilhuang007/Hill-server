package org.thehill.hill175.party;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import io.papermc.paper.command.brigadier.argument.resolvers.PlayerProfileListResolver;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PartyCommandsTest {
    @Test
    void bothInviteCommandsAdvertisePlayerProfilesAndReplaceOnlyTheName() throws Exception {
        Commands registrar = mock(Commands.class);
        PartyService parties = mock(PartyService.class);
        PlayerProfileListResolver resolver = mock(PlayerProfileListResolver.class);
        ArgumentType<PlayerProfileListResolver> profiles = reader -> {
            reader.readUnquotedString();
            return resolver;
        };
        try (var types = mockStatic(ArgumentTypes.class)) {
            types.when(ArgumentTypes::playerProfiles).thenReturn(profiles);
            PartyCommands.register(registrar, parties);
        }
        ArgumentCaptor<LiteralCommandNode<CommandSourceStack>> roots = ArgumentCaptor.captor();
        verify(registrar, times(2)).register(roots.capture(), anyString());
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        roots.getAllValues().forEach(dispatcher.getRoot()::addChild);
        var source = mock(CommandSourceStack.class);
        var player = mock(Player.class);
        when(source.getSender()).thenReturn(player);
        when(parties.suggestedNames(player, "invite", ".fR")).thenReturn(List.of(".Friend"));

        for (List<String> path : List.of(List.of("party", "invite"), List.of("invite"))) {
            var target = (ArgumentCommandNode<?, ?>) dispatcher.findNode(path).getChild("player");
            assertSame(profiles, target.getType());
            String command = String.join(" ", path);
            String typed = command + " .fR";
            List<Suggestion> hints = dispatcher.getCompletionSuggestions(dispatcher.parse(typed, source)).join().getList();
            assertEquals(List.of(command + " .Friend"), hints.stream().map(hint -> hint.apply(typed)).toList());
            dispatcher.execute(hints.getFirst().apply(typed), source);
        }
        verify(parties).execute(player, false, new String[]{"invite", ".Friend"});
        verify(parties).execute(player, true, new String[]{".Friend"});
    }
}
