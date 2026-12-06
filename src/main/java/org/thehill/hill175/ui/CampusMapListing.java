package org.thehill.hill175.ui;

import java.util.ArrayList;
import java.util.List;

/**
 * Wording and paging shared by the Java building list and the Bedrock map form, so both editions show the same
 * official destinations, in the same order, with the same labels.
 */
final class CampusMapListing {
    static final int pageSize = 12;
    static final String instructions = "Choose a number or a name to travel there.";
    static final String buildingListLabel = "Building List";
    static final String backToMapLabel = "Back to Map";
    static final String closeLabel = "Close";
    static final String loadingTitle = "Loading the campus map...";
    static final String loadingBody = "The map image is downloading and opens when it is ready. "
            + "You can also choose a building from the list now.";

    private CampusMapListing() { }

    static int lastPage(int count) { return Math.max(0, (count - 1) / pageSize); }

    static int clampPage(int page, int count) { return Math.clamp(page, 0, lastPage(count)); }

    static <T> List<T> page(List<T> items, int page) {
        int current = clampPage(page, items.size());
        return items.subList(Math.min(current * pageSize, items.size()), Math.min((current + 1) * pageSize, items.size()));
    }

    static String pageInstructions(int page, int count) {
        return instructions + " Page " + (clampPage(page, count) + 1) + " of " + (lastPage(count) + 1) + ".";
    }

    /** One label per destination, in order, as the Java list and the Bedrock form both show them. */
    static List<String> labels(List<CampusMapLabels.Destination> destinations) {
        return destinations.stream().map(CampusMapLabels.Destination::menuLabel).toList();
    }

    /**
     * Bedrock form buttons: every destination in order, then Close. The Hill campus pack places its Close
     * button on the index after the last destination.
     */
    static List<String> bedrockButtons(List<CampusMapLabels.Destination> destinations) {
        var buttons = new ArrayList<>(labels(destinations));
        buttons.add(closeLabel);
        return List.copyOf(buttons);
    }

    /** The command name from a chat line, without the slash or a plugin namespace. */
    static String commandRoot(String message) {
        String line = message == null ? "" : message.strip();
        if (line.startsWith("/")) line = line.substring(1);
        int space = line.indexOf(' ');
        String root = (space < 0 ? line : line.substring(0, space)).toLowerCase(java.util.Locale.ROOT);
        return root.substring(root.indexOf(':') + 1);
    }
}
