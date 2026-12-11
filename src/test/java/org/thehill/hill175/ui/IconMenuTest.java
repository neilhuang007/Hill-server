package org.thehill.hill175.ui;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.thehill.hill175.ui.BedrockFormsTest.Fixture;
import org.thehill.hill175.ui.IconMenu.Icon;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;

class IconMenuTest {
    private static final String gray = "§8";

    @Test
    void onlyActionableIconsBecomeButtonsAndReadOnlyIconsBecomeText() {
        Icon header = new Icon(Material.PLAYER_HEAD, "Neil", "", null).withLore(List.of("Send builds with the emerald.")).withClick(null);
        Icon campus = new Icon(Material.GRASS_BLOCK, "My Campus", "Go to your own copy of the Hill campus.", () -> { });
        Icon empty = new Icon(Material.PAPER, "No recordings yet", "Players appear here after their first recorded session.", null);
        Icon friends = new Icon(Material.PLAYER_HEAD, "Friends", "Invite friends to build in your campus, or visit theirs.", () -> { });
        Icon reset = new Icon(Material.TNT, "Reset My Campus", "", () -> { });
        IconMenu.BedrockLayout layout = IconMenu.bedrockLayout(header, List.of(campus, empty, friends, reset), List.of());
        assertEquals("Neil\nSend builds with the emerald.\n\nNo recordings yet\nPlayers appear here after their first recorded session.",
                layout.content());
        assertEquals(List.of(
                new BedrockForms.Button("My Campus\n" + gray + "Go to your own copy of the Hill campus.", "textures/blocks/grass_side_carried"),
                new BedrockForms.Button("Friends\n" + gray + "Invite friends to build in your campus, or visit theirs.", null),
                new BedrockForms.Button("Reset My Campus", "textures/blocks/tnt_side"),
                new BedrockForms.Button("Close", "textures/blocks/barrier")),
                layout.choices().stream().map(IconMenu.Choice::button).toList());
        assertNull(layout.choices().getLast().action());
    }

    @Test
    void headlessMenusAskToChooseAnOption() {
        IconMenu.BedrockLayout layout = IconMenu.bedrockLayout(null, List.of(new Icon(Material.BOOK, "Help", "Rules.", () -> { })), List.of());
        assertEquals("Choose an option.", layout.content());
        assertEquals(2, layout.choices().size());
    }

    @Test
    void minigameCountsFitOnTheButtonAndTheFullInstructionsRemainVisible() {
        Icon game = new Icon(Material.TNT, "TNT Run", "3 playing · 1 in queue\nKeep moving as the ground falls away.", () -> {});
        IconMenu.BedrockLayout layout = IconMenu.bedrockLayout(null, List.of(game), List.of());
        assertEquals("Choose an option.\n\nTNT Run\nKeep moving as the ground falls away.", layout.content());
        assertEquals("TNT Run\n§8§4§l3§r§8 playing · §4§l1§r§8 in queue§r", layout.choices().getFirst().button().label());
    }

    @Test
    void handWrittenLoreUsesItsFirstLineAsTheSubtitle() {
        Icon revision = new Icon(Material.BRICKS, "Update #3", "", () -> { }).withLore(List.of("Fix the doors", "By Neil"));
        IconMenu.BedrockLayout layout = IconMenu.bedrockLayout(null, List.of(revision), List.of());
        assertEquals("Update #3\n" + gray + "Fix the doors", layout.choices().getFirst().button().label());
    }

    @Test
    void footerButtonsFollowTheIconsInJavaOrderAndCloseIsLast() {
        Icon previous = new Icon(Material.ARROW, "Previous Page", "", () -> { });
        Icon next = new Icon(Material.ARROW, "Next Page", "", () -> { });
        Icon back = new Icon(Material.ARROW, "Go Back", "To Hill Menu", () -> { });
        Icon item = new Icon(Material.COMPASS, "Spawn", "Return to spawn.", () -> { });
        IconMenu.BedrockLayout layout = IconMenu.bedrockLayout(null, List.of(item), List.of(previous, next, back));
        assertEquals(List.of("Spawn\n" + gray + "Return to spawn.", "Previous Page", "Next Page", "Go Back\n" + gray + "To §1§lHill Menu§r§8§r", "Close"),
                layout.choices().stream().map(choice -> choice.button().label()).toList());
        assertEquals("textures/items/arrow", layout.choices().get(1).button().image());
    }

    @Test
    void screensSendOneNativeFormAndTheCloseButtonOnlyClosesIt() {
        Fixture fixture = new Fixture();
        IconMenu menu = new IconMenu(fixture.plugin, fixture.forms, player -> true, player -> "id");
        List<String> ran = new ArrayList<>();
        menu.screen("Hill Menu")
                .add(new Icon(Material.COMPASS, "Spawn", "Return to spawn.", () -> ran.add("spawn")))
                .add(new Icon(Material.PAPER, "Nothing Here", "Come back later.", null))
                .back("Hill Menu", () -> ran.add("back"))
                .show(fixture.player);
        assertEquals("Hill Menu", fixture.transport.title);
        verify(fixture.player).closeInventory();
        assertEquals(3, fixture.transport.buttons.size());
        fixture.transport.response.accept(2);
        fixture.flush();
        assertTrue(fixture.tasks.isEmpty());
        assertTrue(ran.isEmpty());
    }

    @Test
    void tappingAnActionableButtonQueuesItsActionOnTheMainThread() {
        Fixture fixture = new Fixture();
        IconMenu menu = new IconMenu(fixture.plugin, fixture.forms, player -> true, player -> "id");
        menu.screen("Hill Menu")
                .add(new Icon(Material.PAPER, "Nothing Here", "Come back later.", null))
                .add(new Icon(Material.COMPASS, "Spawn", "Return to spawn.", () -> { }))
                .show(fixture.player);
        assertEquals("Spawn\n" + gray + "Return to spawn.", fixture.transport.buttons.getFirst().label());
        fixture.transport.response.accept(0);
        fixture.flush();
        assertEquals(1, fixture.tasks.size());
    }

    @Test
    void confirmationsAreTwoButtonModalFormsAndDismissingChangesNothing() {
        Fixture fixture = new Fixture();
        IconMenu menu = new IconMenu(fixture.plugin, fixture.forms, player -> true, player -> "id");
        menu.confirm(fixture.player, "Reset your campus?", "This cannot be undone.", "Reset My Campus", () -> { }, () -> { });
        assertEquals("Reset your campus?", fixture.transport.title);
        assertEquals("This cannot be undone.", fixture.transport.content);
        assertEquals(List.of("Reset My Campus", "Cancel"), fixture.transport.modalLabels);
        fixture.transport.modalResponse.accept(true);
        fixture.flush();
        assertEquals(1, fixture.tasks.size());
        fixture.tasks.clear();
        menu.confirm(fixture.player, "Reset your campus?", "This cannot be undone.", "Reset My Campus", () -> { }, () -> { });
        fixture.transport.closeResponse.run();
        fixture.flush();
        assertTrue(fixture.tasks.isEmpty());
    }

    @Test
    void aConfirmationWithoutACancelActionStillClosesCleanly() {
        Fixture fixture = new Fixture();
        IconMenu menu = new IconMenu(fixture.plugin, fixture.forms, player -> true, player -> "id");
        menu.confirm(fixture.player, "Sure?", "Really?", "Yes", () -> { }, null);
        fixture.transport.modalResponse.accept(false);
        fixture.flush();
        assertTrue(fixture.tasks.isEmpty());
    }
}
