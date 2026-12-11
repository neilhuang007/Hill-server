package org.thehill.hill175.ui;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class BedrockFormsTest {
    @Test
    void missingFloodgateKeepsJavaMenusAvailableRegardlessOfPlayerName() {
        Fixture fixture = new Fixture();
        when(fixture.player.getName()).thenReturn(".BedrockLookingName");
        BedrockForms forms = new BedrockForms(fixture.plugin);
        assertFalse(forms.isBedrock(fixture.player));
        assertFalse(forms.show(fixture.player, "Menu", "", List.of("Build"), ignored -> fail(), () -> fail()));
    }

    @Test
    void installedButDisabledOrIncompatibleApiDoesNotSilentlyBecomeJava() {
        Fixture fixture = new Fixture();
        Plugin floodgate = mock(Plugin.class);
        when(fixture.server.getPluginManager().getPlugin("floodgate")).thenReturn(floodgate);
        assertThrows(IllegalStateException.class, () -> new BedrockForms(fixture.plugin));
        when(floodgate.isEnabled()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> new BedrockForms(fixture.plugin));
    }

    @Test
    void callbacksWaitForTheMainThreadAndCanRunOnlyOnce() {
        Fixture fixture = new Fixture();
        AtomicInteger selected = new AtomicInteger(-1);
        fixture.open(selected::set);
        fixture.transport.response.accept(1);
        fixture.transport.response.accept(0);
        assertEquals(-1, selected.get());
        fixture.flush();
        assertEquals(1, selected.get());
    }

    @Test
    void replacingAnIdenticalFormInvalidatesItsPreviousToken() {
        Fixture fixture = new Fixture();
        AtomicInteger selected = new AtomicInteger(-1);
        fixture.open(ignored -> fail("Stale form acted"));
        IntConsumer previous = fixture.transport.response;
        fixture.open(selected::set);
        previous.accept(0);
        fixture.transport.response.accept(1);
        fixture.flush();
        assertEquals(1, selected.get());
        assertEquals(1, fixture.transport.closed);
    }

    @Test
    void responseFromAnEarlierConnectionCannotAffectAReconnectedPlayer() {
        Fixture fixture = new Fixture();
        fixture.open(ignored -> fail("Previous connection acted"));
        Player replacement = mock(Player.class);
        when(fixture.server.getPlayer(fixture.playerId)).thenReturn(replacement);
        fixture.transport.response.accept(0);
        fixture.flush();
    }

    @Test
    void clearingAndShutdownInvalidateQueuedResponsesWithoutCallingCloseHandlers() {
        Fixture fixture = new Fixture();
        fixture.open(ignored -> fail("Cleared form acted"));
        fixture.transport.response.accept(0);
        fixture.forms.clear(fixture.player);
        fixture.flush();
        fixture.open(ignored -> fail("Stopped form acted"));
        fixture.transport.response.accept(0);
        fixture.forms.close();
        fixture.flush();
        assertEquals(2, fixture.transport.closed);
        assertFalse(fixture.open(ignored -> fail()));
    }

    @Test
    void invalidButtonIndexReturnsToTheCloseAction() {
        Fixture fixture = new Fixture();
        AtomicInteger closes = new AtomicInteger();
        fixture.forms.show(fixture.player, "Menu", "", List.of("Build"), ignored -> fail(), closes::incrementAndGet);
        fixture.transport.response.accept(99);
        fixture.flush();
        assertEquals(1, closes.get());
    }

    @Test
    void fieldsPreserveInputOrderAndRejectOverlengthResponsesWithoutTruncating() {
        Fixture fixture = new Fixture();
        List<BedrockForms.Field> fields = List.of(new BedrockForms.Field("title", "Title", "Current", 12),
                new BedrockForms.Field("note", "Note", "", 20));
        List<List<String>> results = new ArrayList<>();
        AtomicInteger closes = new AtomicInteger();
        fixture.forms.showFields(fixture.player, "Edit details", "", fields, results::add, closes::incrementAndGet);
        fixture.transport.fieldResponse.accept(List.of("New title", "My note"));
        fixture.flush();
        assertEquals(List.of(List.of("New title", "My note")), results);
        fixture.forms.showFields(fixture.player, "Edit details", "", fields, results::add, closes::incrementAndGet);
        fixture.transport.fieldResponse.accept(List.of("A title exceeding the limit", "My note"));
        fixture.flush();
        assertEquals(1, results.size());
        assertEquals(1, closes.get());
        verify(fixture.player).sendMessage(InstructionText.text("Keep Title to 12 characters, then try again."));
    }

    @Test
    void buttonImagesAreKeptInOrderAndTextOnlyButtonsHaveNone() {
        Fixture fixture = new Fixture();
        AtomicInteger selected = new AtomicInteger(-1);
        List<BedrockForms.Button> choices = List.of(new BedrockForms.Button("Map", "textures/items/map_filled"),
                new BedrockForms.Button("Plain"), new BedrockForms.Button("Blank image", "  "));
        assertTrue(fixture.forms.showButtons(fixture.player, "Menu", null, choices, selected::set, () -> fail()));
        assertEquals("", fixture.transport.content);
        assertEquals("textures/items/map_filled", fixture.transport.buttons.get(0).image());
        assertNull(fixture.transport.buttons.get(1).image());
        assertNull(fixture.transport.buttons.get(2).image());
        fixture.transport.response.accept(2);
        fixture.flush();
        assertEquals(2, selected.get());
    }

    @Test
    void labelOnlyFormsStillSendTextOnlyButtons() {
        Fixture fixture = new Fixture();
        fixture.open(ignored -> { });
        assertEquals(List.of(new BedrockForms.Button("Build"), new BedrockForms.Button("Visit")), fixture.transport.buttons);
    }

    @Test
    void modalFormsReportTheChosenButtonOrCloseOnceOnTheMainThread() {
        Fixture fixture = new Fixture();
        List<Boolean> answers = new ArrayList<>();
        AtomicInteger closes = new AtomicInteger();
        assertTrue(fixture.forms.showModal(fixture.player, "Sure?", "Really?", "Yes", "Cancel", answers::add, closes::incrementAndGet));
        assertEquals(List.of("Yes", "Cancel"), fixture.transport.modalLabels);
        fixture.transport.modalResponse.accept(false);
        fixture.transport.modalResponse.accept(true);
        assertTrue(answers.isEmpty());
        fixture.flush();
        assertEquals(List.of(false), answers);
        fixture.forms.showModal(fixture.player, "Sure?", "Really?", "Yes", "Cancel", answers::add, closes::incrementAndGet);
        fixture.transport.closeResponse.run();
        fixture.flush();
        assertEquals(1, closes.get());
        assertEquals(1, answers.size());
    }

    @Test
    void openingAnotherFormInvalidatesAPendingModal() {
        Fixture fixture = new Fixture();
        fixture.forms.showModal(fixture.player, "Sure?", "Really?", "Yes", "Cancel", ignored -> fail("Stale modal acted"), () -> fail());
        Consumer<Boolean> previous = fixture.transport.modalResponse;
        fixture.open(ignored -> { });
        previous.accept(true);
        fixture.flush();
        assertEquals(1, fixture.transport.closed);
    }

    @Test
    void declinedModalReturnsFalseSoCallersCanFallBack() {
        Fixture fixture = new Fixture();
        fixture.transport.shouldSend = false;
        assertFalse(fixture.forms.showModal(fixture.player, "Sure?", "Really?", "Yes", "Cancel", ignored -> fail(), () -> fail()));
        fixture.transport.modalResponse.accept(true);
        fixture.flush();
    }

    @Test
    void submitHintIsAddedOnlyWhenTheContentDoesNotAlreadyMentionSubmit() {
        Fixture fixture = new Fixture();
        List<BedrockForms.Field> fields = List.of(new BedrockForms.Field("note", "Note", "", 20));
        fixture.forms.showFields(fixture.player, "Edit", "Add a note.", fields, ignored -> { }, () -> { });
        assertEquals("Add a note.\nChoose Submit to save your changes.", fixture.transport.content);
        fixture.forms.showFields(fixture.player, "Edit", "Fill in the note and choose Submit.", fields, ignored -> { }, () -> { });
        assertEquals("Fill in the note and choose Submit.", fixture.transport.content);
        fixture.forms.showFields(fixture.player, "Edit", "Your submitted build.", fields, ignored -> { }, () -> { });
        assertEquals("Your submitted build.\nChoose Submit to save your changes.", fixture.transport.content);
        fixture.forms.showFields(fixture.player, "Edit", null, fields, ignored -> { }, () -> { });
        assertEquals("Choose Submit to save your changes.", fixture.transport.content);
        fixture.forms.showText(fixture.player, "Link", "Copy the link.", fields, ignored -> { }, () -> { });
        assertEquals("Copy the link.", fixture.transport.content);
    }

    @Test
    void offlinePlayerAndFailedSendsCannotLeaveAnActionableForm() {
        Fixture fixture = new Fixture();
        when(fixture.player.isOnline()).thenReturn(false);
        assertFalse(fixture.open(ignored -> fail()));
        when(fixture.player.isOnline()).thenReturn(true);
        fixture.transport.shouldSend = false;
        assertFalse(fixture.open(ignored -> fail()));
        fixture.transport.response.accept(0);
        fixture.flush();
    }

    static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Server server = mock(Server.class);
        final Player player = mock(Player.class);
        final UUID playerId = UUID.randomUUID();
        final FakeTransport transport = new FakeTransport();
        final List<Runnable> tasks = new ArrayList<>();
        final BedrockForms forms;

        Fixture() {
            when(plugin.getServer()).thenReturn(server);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(Logger.getLogger("BedrockFormsTest"));
            when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(server.getScheduler()).thenReturn(scheduler);
            when(player.getUniqueId()).thenReturn(playerId);
            when(player.isOnline()).thenReturn(true);
            when(server.getPlayer(playerId)).thenReturn(player);
            doAnswer(invocation -> { tasks.add(invocation.getArgument(1, Runnable.class)); return null; })
                    .when(scheduler).runTask(eq(plugin), any(Runnable.class));
            forms = new BedrockForms(plugin, transport);
        }

        boolean open(IntConsumer response) {
            return forms.show(player, "Menu", "Choose", List.of("Build", "Visit"), response, () -> fail("Unexpected close"));
        }

        void flush() {
            List<Runnable> pending = List.copyOf(tasks);
            tasks.clear();
            pending.forEach(Runnable::run);
        }
    }

    static final class FakeTransport implements BedrockForms.FormTransport {
        IntConsumer response;
        Runnable closeResponse;
        Consumer<Boolean> modalResponse;
        Consumer<List<String>> fieldResponse;
        String title;
        String content;
        List<BedrockForms.Button> buttons = List.of();
        List<String> modalLabels = List.of();
        List<BedrockForms.Field> fields = List.of();
        int closed;
        boolean shouldSend = true;

        public boolean isBedrock(UUID playerId) { return true; }

        public boolean showButtons(UUID playerId, String title, String content, List<BedrockForms.Button> buttons,
                                   IntConsumer response, Runnable close) {
            this.title = title;
            this.content = content;
            this.buttons = buttons;
            this.response = response;
            this.closeResponse = close;
            return shouldSend;
        }

        public boolean showModal(UUID playerId, String title, String content, String firstLabel, String secondLabel,
                                 Consumer<Boolean> response, Runnable close) {
            this.title = title;
            this.content = content;
            this.modalLabels = List.of(firstLabel, secondLabel);
            this.modalResponse = response;
            this.closeResponse = close;
            return shouldSend;
        }

        public boolean showFields(UUID playerId, String title, String content, List<BedrockForms.Field> fields,
                                  Consumer<List<String>> response, Runnable close) {
            this.title = title;
            this.content = content;
            this.fields = fields;
            this.fieldResponse = response;
            this.closeResponse = close;
            return shouldSend;
        }

        public void close(UUID playerId) { closed++; }
    }
}
