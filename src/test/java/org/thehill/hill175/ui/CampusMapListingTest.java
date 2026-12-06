package org.thehill.hill175.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.thehill.hill175.model.BuildRegion;
import org.thehill.hill175.world.BuildingCatalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CampusMapListingTest {
    @TempDir Path folder;

    @Test void everyJavaPageAndTheBedrockFormShowTheSameOfficialDestinationsInOrder() throws IOException {
        var destinations = officialDestinations();
        List<String> javaLabels = new ArrayList<>();
        for (int page = 0; page <= CampusMapListing.lastPage(destinations.size()); page++) {
            CampusMapListing.page(destinations, page).forEach(destination -> javaLabels.add(destination.menuLabel()));
        }
        var bedrock = CampusMapListing.bedrockButtons(destinations);
        assertEquals(51, destinations.size());
        assertEquals(javaLabels, bedrock.subList(0, destinations.size()));
        assertEquals(javaLabels, CampusMapListing.labels(destinations));
        assertEquals(CampusMapListing.closeLabel, bedrock.getLast());
        assertEquals(destinations.size() + 1, bedrock.size());
        assertEquals(destinations.stream().map(CampusMapLabels.Destination::number).sorted().toList(),
                destinations.stream().map(CampusMapLabels.Destination::number).toList());
    }

    @Test void labelsAreNumberDotNameWithTheOutsideCampusSuffixOnUnavailableEntries() throws IOException {
        var labels = CampusMapListing.labels(officialDestinations());
        assertEquals("1. Meigs House - Admission Office", labels.getFirst());
        assertTrue(labels.contains("6. Alumni Chapel"));
        assertTrue(labels.contains("28. Brookside Country Club (outside campus)"));
        assertEquals(1, labels.stream().filter(label -> label.endsWith(" (outside campus)")).count());
    }

    @Test void theOfficialUnavailableEntryHasTheSameMessageForEveryEdition() throws IOException {
        var brookside = officialDestinations().stream().filter(destination -> destination.number() == 28).findFirst().orElseThrow();
        assertFalse(brookside.available());
        assertEquals("Brookside Country Club is outside the shared campus.", brookside.unavailableReason());
        assertThrows(IllegalStateException.class, brookside::selection);
    }

    @Test void pagesHoldTwelveDestinationsAndClampToTheirRange() {
        var items = java.util.stream.IntStream.range(0, 51).boxed().toList();
        assertEquals(4, CampusMapListing.lastPage(51));
        assertEquals(12, CampusMapListing.page(items, 0).size());
        assertEquals(3, CampusMapListing.page(items, 4).size());
        assertEquals(CampusMapListing.page(items, 4), CampusMapListing.page(items, 99));
        assertEquals(CampusMapListing.page(items, 0), CampusMapListing.page(items, -3));
        assertEquals(0, CampusMapListing.lastPage(0));
        assertTrue(CampusMapListing.page(List.of(), 0).isEmpty());
        assertEquals(0, CampusMapListing.lastPage(12));
        assertEquals(1, CampusMapListing.lastPage(13));
    }

    @Test void instructionsMatchTheBedrockPackFooterAndNameThePage() {
        assertEquals("Choose a number or a name to travel there.", CampusMapListing.instructions);
        assertEquals("Choose a number or a name to travel there. Page 2 of 5.", CampusMapListing.pageInstructions(1, 51));
        assertEquals("Choose a number or a name to travel there. Page 5 of 5.", CampusMapListing.pageInstructions(40, 51));
    }

    @Test void theMapButtonsUseTheSameWordsOnBothEditions() {
        assertEquals("Building List", CampusMapListing.buildingListLabel);
        assertEquals("Back to Map", CampusMapListing.backToMapLabel);
        assertEquals("Close", CampusMapListing.closeLabel);
        assertEquals("Loading the campus map...", CampusMapListing.loadingTitle);
    }

    @Test void commandRootIgnoresTheSlashArgumentsCaseAndNamespace() {
        assertEquals("campus", CampusMapListing.commandRoot("/campus map"));
        assertEquals("hillmenu", CampusMapListing.commandRoot("  /HillMenu  "));
        assertEquals("hub", CampusMapListing.commandRoot("/hill175:hub now"));
        assertEquals("", CampusMapListing.commandRoot("/"));
        assertEquals("", CampusMapListing.commandRoot(null));
    }

    @Test void competitionBuildingListsNeverUseThePackRoutedMapTitle() {
        assertNotEquals(BedrockForms.mapTitle, MenuModule.buildingListTitle(true));
        assertNotEquals(BedrockForms.mapTitle, MenuModule.buildingListTitle(false));
        assertEquals("Choose a Hill Building", MenuModule.buildingListTitle(true));
        assertEquals("Campus Navigation", MenuModule.buildingListTitle(false));
        assertEquals("#6 Alumni Chapel", MenuModule.buildingLabel(
                new BuildingCatalog.Building("alumni-chapel", "Alumni Chapel", 6, 0, 0, 1, 1)));
    }

    /** The real bundled destinations, loaded as the plugin does at startup. */
    private List<CampusMapLabels.Destination> officialDestinations() throws IOException {
        Files.writeString(folder.resolve("hill-campus-template.yml"), """
                revision: campus-v19-2x
                blocks-per-metre: 2
                block-bounds: [-576, 18, -1600, 1407, 319, 415]
                spawn: [228, 91, 154]
                """);
        var catalog = BuildingCatalog.read(folder).buildings();
        var bounds = new BuildRegion("hill_campus", -576, 18, -1600, 1407, 319, 415);
        try (var resource = CampusMapListingTest.class.getResourceAsStream("/campus-map-destinations.json")) {
            return CampusMapLabels.load(folder, resource, bounds, catalog).destinations();
        }
    }
}
