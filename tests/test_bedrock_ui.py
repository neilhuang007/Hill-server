"""Behavioral contract for the Bedrock campus map: one destination list, pins on the official map, scoped routing."""
import hashlib
import importlib.util
import json
import re
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

from PIL import Image

projectRoot = Path(__file__).resolve().parents[1]
moduleSpec = importlib.util.spec_from_file_location("hillBedrockUi", projectRoot / "ops/package-bedrock-ui.py")
packager = importlib.util.module_from_spec(moduleSpec)
sys.modules[moduleSpec.name] = packager
moduleSpec.loader.exec_module(packager)

fixtureDestinations = [
    {"number": 4, "name": "Dining Hall", "buildingId": "athey-dining", "x": 1, "z": 2, "source": "s", "approximate": False},
    {"number": 5, "name": "Class of 1971 Garden", "x": 3, "z": 4, "source": "s", "approximate": True},
    {"number": 6, "name": "Alumni Chapel", "buildingId": "alumni-chapel", "x": 5, "z": 6, "source": "s", "approximate": False},
    {"number": 28, "name": "Brookside Country Club", "available": False,
     "unavailableReason": "Brookside Country Club is outside the shared campus.", "source": "s", "approximate": True},
]
fixtureBounds = {4: [20, 36, 33, 54], 5: [36, 36, 48, 54], 6: [200, 90, 212, 108], 28: [300, 0, 312, 18]}


def label(number, bounds):
    left, top, right, bottom = bounds
    return {"number": number, "centerX": (left + right) / 2, "centerY": (top + bottom) / 2, "bounds": bounds}


def writeFixture(folder: Path, destinations=None, bounds=None, size=(400, 400)) -> tuple[Path, Path]:
    """A small official map folder and destination file that follow the same rules as the real ones."""
    destinations = fixtureDestinations if destinations is None else destinations
    bounds = fixtureBounds if bounds is None else bounds
    image = Image.new("RGB", size, (120, 170, 110))
    imagePath = folder / "campus-map.png"
    image.save(imagePath)
    data = imagePath.read_bytes()
    (folder / "campus-map-source.json").write_text(json.dumps({"images": {"campus-map.png": {
        "pixels": list(size), "sha256": hashlib.sha256(data).hexdigest()}}}), encoding="utf-8")
    labels = {"schema": 1, "width": 360, "rowHeight": 9, "font": "hill175:campus/map_labels", "gapGlyph": "",
              "views": {"full": {"height": 360, "rows": [], "labels": [label(n, b) for n, b in bounds.items()]}}}
    (folder / "campus-map-labels.json").write_text(json.dumps(labels), encoding="utf-8")
    destinationsPath = folder / "destinations.json"
    destinationsPath.write_text(json.dumps({"schema": 1, "destinations": destinations}), encoding="utf-8")
    return destinationsPath, folder


class BedrockUiFixtureTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.folder = Path(self.temporary.name)
        self.addCleanup(self.temporary.cleanup)

    def build(self, **options):
        destinationsPath, assets = writeFixture(self.folder, **options)
        return packager.buildFiles(destinationsPath, assets, packager.defaultCatalog)

    def testButtonsPinsAndListFollowTheDestinationOrderAndCloseIsLast(self):
        files, metadata, _ = self.build()
        screen = json.loads(files["ui/hill_campus.json"])
        self.assertEqual([4, 5, 6, 28], [button["number"] for button in metadata["buttons"]])
        self.assertEqual(4, metadata["closeIndex"])
        pins = [next(iter(control.values())) for control in screen["map_hit_targets"]["controls"]]
        self.assertEqual(list(range(4)), [pin["collection_index"] for pin in pins])
        listed = [next(iter(control.values())) for control in screen["building_list"]["controls"]]
        self.assertEqual(list(range(4)), [entry["collection_index"] for entry in listed])
        for collection in (screen["map_hit_targets"], screen["building_list"]):
            self.assertEqual("collection_panel", collection["type"])
            self.assertEqual("form_buttons", collection["collection_name"])
        self.assertEqual([[0, i * packager.listRowHeight] for i in range(4)], [row["offset"] for row in listed])
        close = packager.findControl(packager.findControl(screen["map_screen"]["controls"], "close_slot")["controls"], "close_button")
        self.assertEqual(4, close["collection_index"])
        self.assertEqual("hillList3", close["$focus_override_up"])

    def testButtonLabelsMatchTheJavaListLabelsIncludingUnavailableEntries(self):
        _, metadata, _ = self.build()
        self.assertEqual(["4. Dining Hall", "5. Class of 1971 Garden", "6. Alumni Chapel",
                          "28. Brookside Country Club (outside campus)"],
                         [button["label"] for button in metadata["buttons"]])
        self.assertEqual([True, True, True, False], [button["available"] for button in metadata["buttons"]])

    def testUnavailableDestinationsGetTheDimPinAndTheSameLabelAsTheirButton(self):
        files, _, _ = self.build()
        controls = json.loads(files["ui/hill_campus.json"])["map_hit_targets"]["controls"]
        keys = [next(iter(control)) for control in controls]
        self.assertEqual(["pin0@hill_campus.map_pin", "pin1@hill_campus.map_pin", "pin2@hill_campus.map_pin",
                          "pin3@hill_campus.map_pin_unavailable"], keys)
        self.assertEqual("28. Brookside Country Club (outside campus)", controls[3][keys[3]]["$button_tts_header"])

    def testPinCoversItsPrintedNumberAndNoPinsOverlap(self):
        _, metadata, _ = self.build()
        rectangles = []
        for button in metadata["buttons"]:
            left, top, right, bottom = button["labelBoundsPx"]
            pinLeft, pinTop, pinRight, pinBottom = button["pinRectPx"]
            self.assertTrue(pinLeft <= left and pinTop <= top and pinRight >= right and pinBottom >= bottom)
            self.assertTrue(0 <= pinLeft and 0 <= pinTop and pinRight <= 360 and pinBottom <= 360)
            rectangles.append((pinLeft, pinTop, pinRight, pinBottom))
        for index, first in enumerate(rectangles):
            for second in rectangles[index + 1:]:
                self.assertFalse(packager.overlaps(first, second))

    def testCrowdedNumbersShrinkTheirPinsInsteadOfOverlapping(self):
        packed = {4: [20, 36, 33, 54], 5: [34, 36, 46, 54], 6: [200, 90, 212, 108], 28: [300, 0, 312, 18]}
        _, metadata, _ = self.build(bounds=packed)
        first, second = metadata["buttons"][0]["pinRectPx"], metadata["buttons"][1]["pinRectPx"]
        self.assertFalse(packager.overlaps(first, second))
        self.assertLess(first[2] - first[0], 13 + 2 * packager.maxPinPadding)

    def testPinPositionsArePercentagesOfTheSquareMapPanel(self):
        files, metadata, _ = self.build()
        screen = json.loads(files["ui/hill_campus.json"])
        pin = next(iter(screen["map_hit_targets"]["controls"][2].values()))  # destination 6
        row = metadata["buttons"][2]
        self.assertEqual(f"{row['pin']['left'] * 100:.5f}%", pin["offset"][0])
        self.assertEqual(f"{row['pin']['top'] * 100:.5f}%", pin["offset"][1])
        mapArea = packager.findControl(screen["map_screen"]["controls"], "map_area")
        chart = packager.findControl(mapArea["controls"], "chart")
        pins = packager.findControl(mapArea["controls"], "pins")
        self.assertEqual("textures/hill175/official_map", chart["texture"])
        for control in (chart, pins):
            self.assertEqual(["100%y", "100%"], control["size"])
            self.assertEqual(("center", "center"), (control["anchor_from"], control["anchor_to"]))
            self.assertNotIn("max_size", control)
        self.assertLess(chart["layer"], pins["layer"])

    def testLabelsThatDoNotMatchTheDestinationsFailLoudly(self):
        missingLabel = {number: bounds for number, bounds in fixtureBounds.items() if number != 6}
        with self.assertRaisesRegex(ValueError, "do not match the destinations"):
            self.build(bounds=missingLabel)
        extraLabel = dict(fixtureBounds)
        extraLabel[7] = [100, 99, 112, 117]
        with self.assertRaisesRegex(ValueError, "do not match the destinations"):
            self.build(bounds=extraLabel)

    def testInconsistentLabelGeometryFailsLoudly(self):
        overlapping = dict(fixtureBounds)
        overlapping[5] = [30, 36, 42, 54]
        with self.assertRaisesRegex(ValueError, "overlap"):
            self.build(bounds=overlapping)
        offGrid = dict(fixtureBounds)
        offGrid[5] = [36, 37, 48, 54]
        with self.assertRaisesRegex(ValueError, "label bounds"):
            self.build(bounds=offGrid)

    def testDestinationRulesMatchTheJavaLoader(self):
        smuggled = [dict(fixtureDestinations[3], x=1)]
        with self.assertRaisesRegex(ValueError, "teleport target"):
            self.build(destinations=smuggled + fixtureDestinations[:3])
        wrongBuilding = [dict(fixtureDestinations[2], number=7)]
        with self.assertRaisesRegex(ValueError, "does not match school map number"):
            self.build(destinations=wrongBuilding + fixtureDestinations[:2] + fixtureDestinations[3:])
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            self.build(destinations=fixtureDestinations + [fixtureDestinations[0]])

    def testMapImageMustMatchItsSourceRecordAndBeSquare(self):
        destinationsPath, assets = writeFixture(self.folder)
        (assets / "campus-map.png").write_bytes(b"tampered")
        with self.assertRaisesRegex(ValueError, "does not match campus-map-source"):
            packager.buildFiles(destinationsPath, assets, packager.defaultCatalog)
        with tempfile.TemporaryDirectory() as other:
            destinationsPath, assets = writeFixture(Path(other), size=(400, 300))
            with self.assertRaisesRegex(ValueError, "must be square"):
                packager.buildFiles(destinationsPath, assets, packager.defaultCatalog)

    def testLabelsMustBeForTheJavaResourcePackBesideThem(self):
        destinationsPath, assets = writeFixture(self.folder)
        (assets / "campus-pack.zip").write_bytes(b"some other pack")
        with self.assertRaisesRegex(ValueError, "resource pack do not match"):
            packager.buildFiles(destinationsPath, assets, packager.defaultCatalog)

    def testMapTextureIsScaledToTheConfiguredSquareSize(self):
        files, metadata, texture = self.build()
        self.assertEqual((packager.mapTextureSize,) * 2, texture.size)
        self.assertIn("textures/hill175/official_map.png", files)
        self.assertEqual(packager.mapTextureSize, metadata["textureSize"])

    def testPackIsRepeatableAndRecordsItsInputs(self):
        destinationsPath, assets = writeFixture(self.folder)
        first, second = [self.folder / filename for filename in ("first.mcpack", "second.mcpack")]
        packager.package(destinationsPath, assets, packager.defaultCatalog, first)
        summary = packager.package(destinationsPath, assets, packager.defaultCatalog, second)
        self.assertEqual(first.read_bytes(), second.read_bytes())
        self.assertEqual((4, 4, 4), (summary["buttons"], summary["pins"], summary["closeIndex"]))
        with zipfile.ZipFile(first) as archive:
            metadata = json.loads(archive.read("hill-campus-map.json"))
            self.assertEqual(hashlib.sha256(destinationsPath.read_bytes()).hexdigest(), metadata["destinationsSha256"])
            self.assertIn("ui/_ui_defs.json", archive.namelist())
            self.assertIsNone(archive.testzip())


class BedrockUiSourceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.screen = json.loads((packager.sourceRoot / "ui/hill_campus.json").read_text(encoding="utf-8"))

    def testOnlyExactMapAndQrTitlesUseCustomUiAndVanillaFormsRemainIntact(self):
        hook = json.loads((packager.sourceRoot / "ui/server_form.json").read_text(encoding="utf-8"))
        self.assertEqual({"namespace", "main_screen_content", "custom_input"}, set(hook))
        self.assertEqual({"$max_text_edit_length": 2048}, hook["custom_input"])  # Long sign-in links stay whole.
        factory = hook["main_screen_content"]["controls"][0]["server_form_factory"]
        self.assertEqual("@hill_campus.form_router", factory["control_ids"]["long_form"])
        self.assertEqual("@server_form.custom_form", factory["control_ids"]["custom_form"])  # CustomForms stay vanilla.
        for removed in ("custom_router", "sign_in_screen", "sign_in_body", "sign_in_qr_column"):
            self.assertNotIn(removed, self.screen)
        controls = self.screen["form_router"]["controls"]
        titles = ["Hill Campus Map", "Hill School Sign In QR", "Hill School Sign In QR Code",
                  "Personal Campus Download QR", "Personal Campus Download QR Code"]
        self.assertEqual(4, len(controls))
        wrapped = controls[0]
        for i, title in enumerate(titles):
            panel = wrapped[f"exclude_{i}"]
            self.assertEqual(f"(not (#title_text = '{title}'))", panel["bindings"][1]["source_property_name"])
            wrapped = panel["controls"][0]
        self.assertEqual({"vanilla@server_form.long_form": {}}, wrapped)
        for route, expression in zip(controls[1:], [f"(#title_text = '{titles[0]}')",
                    f"((#title_text = '{titles[1]}') or (#title_text = '{titles[2]}'))",
                    f"((#title_text = '{titles[3]}') or (#title_text = '{titles[4]}'))"]):
            panel = next(iter(route.values()))
            self.assertEqual(expression, panel["bindings"][1]["source_property_name"])
            self.assertEqual("#visible", panel["bindings"][1]["target_property_name"])
        self.assertNotIn("third_party_server_screen", hook)  # Vanilla Escape / gamepad Back mappings survive.

    def testSignInQrPanelUsesLocalTexturesForEveryTwoByTwoModuleTile(self):
        import io
        textures = packager.signInTileTextures()
        for tile in range(16):
            image = Image.open(io.BytesIO(textures[f"textures/hill175/qr/tile_{tile:x}.png"]))
            for bit in range(4):
                pixel = image.getpixel((4 + bit % 2 * 8, 4 + bit // 2 * 8))
                self.assertEqual((0, 0, 0) if tile & (1 << bit) else (255, 255, 255), pixel)
        for side in (44, 84):
            panel = packager.signInTilePanel(side, "Example")
            self.assertEqual((side // 2) ** 2, len(panel["controls"]))
            for index, entry in enumerate(panel["controls"]):
                tile = next(iter(entry.values()))
                x, y = index % (side // 2), index // (side // 2)
                self.assertEqual([packager.percent((4 + 2 * coord) / (side + 8)) for coord in (x, y)], tile["offset"])
                self.assertEqual([packager.percent(2 / (side + 8))] * 2, tile["size"])
                end = 7 + 3 * index
                self.assertEqual(f"('textures/hill175/qr/tile_' + (('%.{end}s' * #form_text) - ('%.{end-1}s' * #form_text)))",
                                 tile["bindings"][1]["source_property_name"])
                self.assertEqual("#texture", tile["bindings"][1]["target_property_name"])
        area = self.screen["sign_in_link_qr_area"]
        self.assertEqual(["48%", "100%x"], area["size"])
        self.assertEqual("textures/ui/White", area["controls"][0]["qr_border"]["texture"])
        self.assertEqual(["small@hill_campus.sign_in_small_tiles", "large@hill_campus.sign_in_large_tiles"],
                         [next(iter(entry)) for entry in area["controls"][1:]])

    def testSignInLinkScreenKeepsTheVanillaCopyButtonOnCollectionIndexZero(self):
        steps = self.screen["sign_in_link_steps"]["controls"]
        copySlot = next(control["copy_slot"] for control in steps if "copy_slot" in control)
        self.assertEqual("form_buttons", copySlot["collection_name"])
        self.assertEqual(30, copySlot["size"][1])
        copyButton = copySlot["controls"][0]["copy@hill_campus.form_button"]
        self.assertEqual(0, copyButton["collection_index"])
        texts = [re.sub("§.", "", next(iter(control.values())).get("text", "")) for control in steps]
        self.assertIn("1. Scan the QR code with your phone camera.", texts)
        self.assertIn("Playing on this phone or tablet? Choose Copy sign-in link.", texts)

    def testFooterTellsPlayersToChooseANumberOrANameAndNeverMentionsProjects(self):
        footer = packager.findControl(self.screen["map_screen"]["controls"], "footer")
        self.assertIn("§b§la number or a name§r", footer["text"])
        visible = re.sub("§.", "", footer["text"])
        self.assertEqual(packager.instructions, visible)
        self.assertEqual("Choose a number or a name to travel there.", visible)
        self.assertNotIn("start your project", json.dumps(self.screen).lower())

    def testButtonsUseTheNativeCollectionClickAndTheXClosesThroughMenuExit(self):
        nativeButton = self.screen["form_button@common_buttons.light_text_button"]
        self.assertEqual("button.form_button_click", nativeButton["$pressed_button_name"])
        self.assertIn({"binding_type": "collection_details", "binding_collection_name": "form_buttons"},
                      nativeButton["bindings"])
        close = packager.findControl(self.screen["map_screen"]["controls"], "close")
        self.assertEqual("button.menu_exit", close["$pressed_button_name"])

    def testPinsShowTheirLabelOnNativeHoverAndControllerFocus(self):
        pin = self.screen["map_pin@hill_campus.form_button"]
        self.assertEqual("none", pin["$button_text_binding_type"])
        self.assertEqual("hill_campus.pin_state", pin["$button_state_panel"])
        tooltip = self.screen["pin_state"]["controls"][1]["building_name"]
        self.assertEqual("($hover_state or $pressed_state)", tooltip["visible"])
        self.assertEqual("$button_tts_header", tooltip["controls"][1]["name"]["text"])

    def testManifestHeaderAndModuleVersionsAreBumpedTogether(self):
        manifest = json.loads((packager.sourceRoot / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual([1, 2, 7], manifest["header"]["version"])
        self.assertEqual([[1, 2, 7]], [module["version"] for module in manifest["modules"]])
        self.assertEqual("1.2.7", packager.packVersion(manifest))
        manifest["modules"][0]["version"] = [1, 0, 1]
        with self.assertRaisesRegex(ValueError, "must match"):
            packager.packVersion(manifest)


class OfficialMapPackTest(unittest.TestCase):
    """The real destination list and official map, when this machine has the gallery assets."""

    @classmethod
    def setUpClass(cls):
        if not (packager.defaultMapAssets / "campus-map.png").is_file():
            raise unittest.SkipTest("The official campus map assets are not on this machine.")
        cls.files, cls.metadata, _ = packager.buildFiles(
            packager.defaultDestinations, packager.defaultMapAssets, packager.defaultCatalog)
        cls.official = json.loads(packager.defaultDestinations.read_text(encoding="utf-8"))["destinations"]

    def testEveryOfficialDestinationIsAButtonPinAndListEntryInOrder(self):
        numbers = sorted(destination["number"] for destination in self.official)
        self.assertEqual(numbers, [button["number"] for button in self.metadata["buttons"]])
        self.assertEqual(len(numbers), self.metadata["closeIndex"])
        self.assertEqual(list(range(len(numbers))), [button["index"] for button in self.metadata["buttons"]])
        screen = json.loads(self.files["ui/hill_campus.json"])
        self.assertEqual(len(numbers), len(screen["map_hit_targets"]["controls"]))
        self.assertEqual(len(numbers), len(screen["building_list"]["controls"]))

    def testButtonLabelsEqualTheJavaMenuLabels(self):
        names = {destination["number"]: destination["name"] for destination in self.official}
        for button in self.metadata["buttons"]:
            suffix = "" if button["available"] else " (outside campus)"
            self.assertEqual(f"{button['number']}. {names[button['number']]}{suffix}", button["label"])
        brookside = next(button for button in self.metadata["buttons"] if button["number"] == 28)
        self.assertEqual("28. Brookside Country Club (outside campus)", brookside["label"])

    def testEveryPinContainsTheNumberTheJavaMapMakesClickable(self):
        labels = json.loads((packager.defaultMapAssets / "campus-map-labels.json").read_text(encoding="utf-8"))
        centers = {item["number"]: (item["centerX"], item["centerY"]) for item in labels["views"]["full"]["labels"]}
        for button in self.metadata["buttons"]:
            left, top, right, bottom = button["pinRectPx"]
            centerX, centerY = centers[button["number"]]
            self.assertTrue(left <= centerX < right and top <= centerY < bottom, button["label"])


if __name__ == "__main__":
    unittest.main()
