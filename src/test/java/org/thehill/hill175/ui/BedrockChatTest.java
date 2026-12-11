package org.thehill.hill175.ui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.ui.BedrockFormsTest.Fixture;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BedrockChatTest {
    @AfterEach
    void uninstall() { BedrockChat.uninstall(); }

    @Test
    void clickableTextBecomesOneActionWithoutItsBrackets() {
        Component message = Component.text("The blueprint changed. ")
                .append(Component.text("[Choose What to Keep]").clickEvent(ClickEvent.runCommand("/blueprint fix")))
                .append(Component.text(" or "))
                .append(Component.text("[Show Me]").clickEvent(ClickEvent.suggestCommand("/blueprint news")))
                .append(Component.text("https://example.org/preview").clickEvent(ClickEvent.openUrl("https://example.org/preview")));
        assertEquals(List.of(
                new BedrockChat.Action(BedrockChat.Kind.run, "Choose What to Keep", "/blueprint fix"),
                new BedrockChat.Action(BedrockChat.Kind.suggest, "Show Me", "/blueprint news"),
                new BedrockChat.Action(BedrockChat.Kind.link, "https://example.org/preview", "https://example.org/preview")),
                BedrockChat.collectActions(message));
        assertTrue(BedrockChat.collectActions(Component.text("Nothing to click.")).isEmpty());
    }

    @Test
    void messagesAlwaysReachChatAndBedrockPlayersAlsoGetTheSameActions() {
        Fixture fixture = readyFixture();
        Component message = Component.text("Join? ").append(Component.text("[Accept & Join]")
                .clickEvent(ClickEvent.runCommand("/party accept abc")));
        BedrockChat.send(fixture.player, message, "Campus invitation");
        verify(fixture.player).sendMessage(message);
        assertEquals("Campus invitation", fixture.transport.title);
        assertEquals("§7Join? [§b§lAccept & Join§r§7]§r", fixture.transport.content);
        assertEquals(List.of("Accept & Join", "Close"), fixture.transport.buttons.stream().map(BedrockForms.Button::label).toList());
        fixture.transport.response.accept(0);
        fixture.flush();
        verify(fixture.player).performCommand("party accept abc");
    }

    @Test
    void closeLeavesTheFormWithoutRunningAnything() {
        Fixture fixture = readyFixture();
        BedrockChat.send(fixture.player, Component.text("[Go]").clickEvent(ClickEvent.runCommand("/go")));
        fixture.transport.response.accept(1);
        fixture.flush();
        verify(fixture.player, never()).performCommand("go");
    }

    @Test
    void suggestedCommandsOpenAnEditableFormAndRunTheEditedCommand() {
        Fixture fixture = readyFixture();
        BedrockChat.send(fixture.player, Component.text("abc").clickEvent(ClickEvent.suggestCommand("/campusbackup restore abc confirm")));
        fixture.transport.response.accept(0);
        fixture.flush();
        assertEquals("campusbackup restore abc confirm", fixture.transport.fields.getFirst().initial());
        fixture.transport.fieldResponse.accept(List.of("campusbackup restore abc confirm"));
        fixture.flush();
        verify(fixture.player).performCommand("campusbackup restore abc confirm");
    }

    @Test
    void aButtonLabelReplacesALongClickedMessage() {
        Fixture fixture = readyFixture();
        BedrockChat.send(fixture.player, Component.text("Restore only the library? Confirm with the command.")
                .clickEvent(ClickEvent.suggestCommand("/campusbackup restore a lib confirm")), "Restore this area", "Prepare restore");
        assertEquals(List.of("Prepare restore", "Close"), fixture.transport.buttons.stream().map(BedrockForms.Button::label).toList());
    }

    @Test
    void batchesCarryNotesAndFormOnlyActionsInOneForm() {
        Fixture fixture = readyFixture();
        BedrockChat.batch(fixture.player, "Blueprint requests")
                .sendText("Waiting builds")
                .note("Library roof | PENDING")
                .action("Start review", ClickEvent.runCommand("/review"))
                .open();
        verify(fixture.player).sendMessage("Waiting builds");
        assertEquals("Waiting builds\nLibrary roof | PENDING", fixture.transport.content);
        assertEquals(List.of("Start review", "Close"), fixture.transport.buttons.stream().map(BedrockForms.Button::label).toList());
    }

    @Test
    void messagesWithoutActionsAndAfterUninstallGetNoForm() {
        Fixture fixture = readyFixture();
        BedrockChat.send(fixture.player, Component.text("Just text."));
        assertTrue(fixture.transport.buttons.isEmpty());
        verify(fixture.player).sendMessage(Component.text("Just text."));
        BedrockChat.uninstall();
        BedrockChat.send(fixture.player, Component.text("[Go]").clickEvent(ClickEvent.runCommand("/go")));
        assertTrue(fixture.transport.buttons.isEmpty());
    }

    private static Fixture readyFixture() {
        Fixture fixture = new Fixture();
        when(fixture.server.isPrimaryThread()).thenReturn(true);
        when(fixture.player.getTicksLived()).thenReturn(1000);
        BedrockChat.install(fixture.plugin, fixture.forms);
        return fixture;
    }
}
