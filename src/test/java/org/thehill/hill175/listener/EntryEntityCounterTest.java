package org.thehill.hill175.listener;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.thehill.hill175.blueprint.BlueprintOutlines;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.Category;
import org.thehill.hill175.model.Entry;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EntryEntityCounterTest {
    private final World world = mock(World.class);

    private Entry entry(BuildRegion region) {
        when(world.getName()).thenReturn(region.worldName());
        return new Entry(UUID.randomUUID(), Category.PLACE, Set.of("builder"), region.worldName(), region, 0);
    }

    private Entity entityAt(double x, double y, double z, String... tags) {
        Entity entity = mock(Entity.class);
        when(entity.getUniqueId()).thenReturn(UUID.randomUUID());
        when(entity.getLocation()).thenReturn(new Location(world, x, y, z));
        when(entity.getScoreboardTags()).thenReturn(Set.of(tags));
        return entity;
    }

    @Test
    void queriesOnlyTheEntryRegionAndNeverScansTheWholeWorld() {
        Entry entry = entry(new BuildRegion("plot", 100, 0, 100, 120, 40, 120));
        List<Entity> nearby = new ArrayList<>(List.of(
                entityAt(105.5, 10, 105.5),
                entityAt(120.5, 10, 120.5),
                entityAt(121.5, 10, 105.5),
                entityAt(110.5, 10, 110.5, BlueprintOutlines.TAG)));
        when(world.getNearbyEntities(any(BoundingBox.class))).thenReturn(new ArrayList<>(nearby));

        int count = EntryEntityCounter.count(world, entry, 128);

        assertEquals(2, count, "only untagged entities whose block lies inside the editable region are counted");
        verify(world, never()).getEntities();
        ArgumentCaptor<BoundingBox> box = ArgumentCaptor.forClass(BoundingBox.class);
        verify(world).getNearbyEntities(box.capture());
        assertTrue(box.getValue().contains(100, 0, 100) && box.getValue().contains(121, 41, 121),
                "the query box covers the whole inclusive block region");
        assertTrue(box.getValue().getWidthX() < 30 && box.getValue().getWidthZ() < 30, "and little more than that");
    }

    @Test
    void stopsCountingOnceTheLimitIsExceeded() {
        Entry entry = entry(new BuildRegion("plot", 0, 0, 0, 20, 40, 20));
        List<Entity> crowd = new ArrayList<>();
        for (int index = 0; index < 50; index++) {
            crowd.add(entityAt(5.5, 10, 5.5));
        }
        when(world.getNearbyEntities(any(BoundingBox.class))).thenReturn(crowd);

        int count = EntryEntityCounter.count(world, entry, 10);

        assertEquals(11, count);
    }

    @Test
    void anEntityInOverlappingEditablePartsIsCountedOnce() {
        BuildRegion region = new BuildRegion("plot", 0, 0, 0, 40, 40, 40);
        Entry entry = entry(region);
        entry.editableRegions(List.of(new BuildRegion("plot", 0, 0, 0, 30, 40, 30), new BuildRegion("plot", 10, 0, 10, 40, 40, 40)));
        Entity shared = entityAt(15.5, 10, 15.5);
        when(world.getNearbyEntities(any(BoundingBox.class))).thenReturn(List.of(shared));

        assertEquals(1, EntryEntityCounter.count(world, entry, 128));
    }

    @Test
    void aHugeRegionFallsBackToTheWorldScanInsteadOfAGiantBoxQuery() {
        Entry entry = entry(new BuildRegion("plot", 0, 0, 0, 5_000, 40, 5_000));
        Entity inside = entityAt(10.5, 10, 10.5);
        when(world.getEntities()).thenReturn(List.of(inside));

        assertEquals(1, EntryEntityCounter.count(world, entry, 128));
        verify(world, never()).getNearbyEntities(any(BoundingBox.class));
    }
}
