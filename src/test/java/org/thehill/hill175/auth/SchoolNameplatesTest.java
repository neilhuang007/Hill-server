package org.thehill.hill175.auth;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SchoolNameplatesTest {
    @Test void onlyVerifiedViewersSeeTheDirectoryNameAndLogoutRemovesIt() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        Server server = mock(Server.class);
        World world = mock(World.class);
        Player subject = mock(Player.class), viewer = mock(Player.class), lobby = mock(Player.class);
        for (Player p : List.of(subject, viewer, lobby)) when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(plugin.getServer()).thenReturn(server);
        doReturn(List.of(subject, viewer, lobby)).when(server).getOnlinePlayers();
        when(subject.getTrackedBy()).thenReturn(Set.of(viewer, lobby));
        when(viewer.canSee(subject)).thenReturn(true);
        when(lobby.canSee(subject)).thenReturn(true);
        when(subject.getWorld()).thenReturn(world);
        when(subject.getLocation()).thenAnswer(call -> new Location(world, 1, 2, 3));
        TextDisplay display = mock(TextDisplay.class);
        when(display.getLocation()).thenReturn(new Location(world, 1, 2.28, 3));
        when(world.spawn(any(Location.class), eq(TextDisplay.class), org.mockito.ArgumentMatchers.<Consumer<TextDisplay>>any())).thenAnswer(call -> {
            call.<Consumer<TextDisplay>>getArgument(2).accept(display);
            return display;
        });
        Component schoolName = Component.text("Hill Student");
        var verified = Map.of(subject, schoolName, viewer, Component.text("Hill Teacher"));
        var names = new SchoolNameplates(plugin, verified::get);
        names.tick();
        names.tick();
        names.tick();
        verify(display).setVisibleByDefault(false);
        verify(display, atLeastOnce()).text(schoolName);
        verify(viewer).showEntity(plugin, display);
        verify(lobby, never()).showEntity(any(), any());
        names.removePlayer(viewer);
        verify(viewer).hideEntity(plugin, display);
        names.removePlayer(subject);
        verify(display).remove();
    }
}
