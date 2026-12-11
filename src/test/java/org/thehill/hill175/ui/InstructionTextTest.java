package org.thehill.hill175.ui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InstructionTextTest {
    @Test void helpSeparatesCompleteCommandsFromProse() {
        String help = "Use /party invite <online player> or //paste [-a], then /hub.";
        Component message = InstructionText.text(help);
        assertEquals(help, PlainTextComponentSerializer.plainText().serialize(message));
        assertEquals(InstructionText.BODY, message.color());
        assertEquals(java.util.List.of(Component.text("Use "), InstructionText.action("/party invite <online player>"),
                Component.text(" or "), InstructionText.action("//paste [-a]"), Component.text(", then "),
                InstructionText.action("/hub"), Component.text(".")), message.children());
        assertNull(message.clickEvent());
    }

    @Test void queueTotalsAreDistinctFromLabelsAndControls() {
        Component message = InstructionText.text("12/10 queued. Right-click Leave Queue or use /leave.");
        assertEquals(InstructionText.value("12/10"), message.children().getFirst());
        assertTrue(message.children().contains(InstructionText.action("Leave Queue")));
        assertTrue(message.children().contains(InstructionText.action("/leave")));
        assertEquals(Component.text("Please try again.", NamedTextColor.RED),
                InstructionText.text("Please try again.", NamedTextColor.RED));
    }

    @Test void bedrockHighlightEndsBeforeFollowingTextAndPreservesEncodedFormData() {
        assertEquals("§7§e§l0§r§7 in queue§r", InstructionText.bedrock("0 in queue", false));
        assertEquals("§8§4§l12§r§8 playing · §4§l0§r§8 in queue§r", InstructionText.bedrock("12 playing · 0 in queue", true));
        String pixels = "Scan§1§2§3§r the map. Type /verify.";
        assertEquals(pixels, InstructionText.bedrock(pixels, false));
    }
}
