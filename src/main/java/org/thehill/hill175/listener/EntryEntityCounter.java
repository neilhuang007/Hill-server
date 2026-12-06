package org.thehill.hill175.listener;

import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.util.BoundingBox;
import org.thehill.hill175.blueprint.BlueprintOutlines;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.model.Entry;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Counts the decorative entities inside an entry's editable regions without scanning the whole world.
 * Only the regions' own chunk sections are queried, and counting stops as soon as the limit is passed.
 */
final class EntryEntityCounter {
    /** Regions wider than this many chunks fall back to a world scan instead of a huge box query. */
    static final int MAX_QUERY_CHUNKS = 4096;
    private static final double QUERY_MARGIN = 1.0;

    private EntryEntityCounter() {
    }

    /** Returns the number of counted entities, or a value above {@code limit} as soon as the limit is exceeded. */
    static int count(World world, Entry entry, int limit) {
        Set<UUID> counted = new HashSet<>();
        for (BuildRegion part : entry.editableRegions()) {
            if (addCountedEntities(counted, candidates(world, part), entry, limit)) {
                break;
            }
        }
        return counted.size();
    }

    private static boolean addCountedEntities(Set<UUID> counted, Collection<Entity> candidates, Entry entry, int limit) {
        for (Entity entity : candidates) {
            if (isCounted(entity, entry)) {
                counted.add(entity.getUniqueId());
            }
            if (counted.size() > limit) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCounted(Entity entity, Entry entry) {
        return !entity.getScoreboardTags().contains(BlueprintOutlines.TAG)
                && entry.containsEditable(entity.getLocation());
    }

    private static Collection<Entity> candidates(World world, BuildRegion part) {
        if (chunkArea(part) > MAX_QUERY_CHUNKS) {
            return world.getEntities();
        }
        return world.getNearbyEntities(queryBox(part));
    }

    static long chunkArea(BuildRegion part) {
        long chunksX = (part.maxX() >> 4) - (part.minX() >> 4) + 1L;
        long chunksZ = (part.maxZ() >> 4) - (part.minZ() >> 4) + 1L;
        return chunksX * chunksZ;
    }

    /** Block-inclusive region bounds, padded so entities exactly on a face are still returned for the exact check. */
    static BoundingBox queryBox(BuildRegion part) {
        return new BoundingBox(
                part.minX() - QUERY_MARGIN, part.minY() - QUERY_MARGIN, part.minZ() - QUERY_MARGIN,
                part.maxX() + 1 + QUERY_MARGIN, part.maxY() + 1 + QUERY_MARGIN, part.maxZ() + 1 + QUERY_MARGIN
        );
    }
}
