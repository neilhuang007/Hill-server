"""Behavioral contract for native map indexes, coordinate provenance and scoped routing."""
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

projectRoot = Path(__file__).resolve().parents[1]
moduleSpec = importlib.util.spec_from_file_location("hillBedrockUi", projectRoot / "ops/package-bedrock-ui.py")
packager = importlib.util.module_from_spec(moduleSpec)
sys.modules[moduleSpec.name] = packager
moduleSpec.loader.exec_module(packager)


class BedrockUiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.files, cls.metadata, _ = packager.buildFiles(packager.defaultCatalog)
        cls.screen = json.loads(cls.files["ui/hill_campus.json"])
        cls.catalog = packager.readCatalog(packager.defaultCatalog)

    def testEveryMapTargetMatchesItsRealFormIndexAndCatalogIdentity(self):
        self.assertEqual(36, len(self.catalog))
        self.assertEqual(len(self.catalog), self.metadata["backIndex"])
        rows = self.metadata["buttons"]
        self.assertEqual([building.id for building in self.catalog], [row["id"] for row in rows])
        for index, row in enumerate(rows):
            self.assertEqual(index, row["index"])
            self.assertEqual(self.catalog[index].mapNumber, row["mapNumber"])
            self.assertEqual(self.catalog[index].name, row["name"])

    def testPinLeadersResolveToTheMeasuredFootprintCenters(self):
        for building, row in zip(self.catalog, self.metadata["buttons"]):
            minX, minZ, maxX, maxZ = row["viewBoundsXz"]
            pointX, pointY = row["footprintCenter"]
            self.assertAlmostEqual(building.center[0], minX + pointX * (maxX - minX))
            self.assertAlmostEqual(building.center[1], minZ + pointY * (maxZ - minZ))
            self.assertTrue(all(0 < coordinate < 1 for coordinate in row["pinPosition"]))
            self.assertEqual(list(building.bounds), list(row["boundsXz"]))

    def testEveryBuildingHasBothANativePinAndANamedScrollableButton(self):
        indexes = []
        for view in ("central", "north"):
            for control in self.screen[f"{view}_map"]["controls"][1:]:
                button = next(iter(control.values()))
                indexes.append(button["collection_index"])
                self.assertIn(button["$button_tts_header"], [building.name for building in self.catalog])
        self.assertEqual(list(range(36)), sorted(indexes))
        for index, control in enumerate(self.screen["building_list"]["controls"]):
            self.assertEqual(index, next(iter(control.values()))["collection_index"])
        nativeButton = self.screen["form_button@common_buttons.light_text_button"]
        self.assertEqual("button.form_button_click", nativeButton["$pressed_button_name"])
        self.assertIn({"binding_type": "collection_details", "binding_collection_name": "form_buttons"},
                      nativeButton["bindings"])

    def testOnlyTheExactMapTitleUsesCustomUiAndVanillaFormsRemainIntact(self):
        hook = json.loads(self.files["ui/server_form.json"])
        self.assertEqual({"namespace", "main_screen_content", "custom_input"}, set(hook))
        self.assertEqual({"$max_text_edit_length": 2048}, hook["custom_input"])  # Long sign-in links stay whole.
        factory = hook["main_screen_content"]["controls"][0]["server_form_factory"]
        self.assertEqual("@hill_campus.form_router", factory["control_ids"]["long_form"])
        self.assertEqual("@server_form.custom_form", factory["control_ids"]["custom_form"])  # CustomForms stay vanilla.
        for removed in ("custom_router", "sign_in_screen", "sign_in_body", "sign_in_qr_column"):
            self.assertNotIn(removed, self.screen)
        controls = self.screen["form_router"]["controls"]
        self.assertEqual(3, len(controls))
        vanilla = controls[0]["vanilla@server_form.long_form"]
        campus = controls[1]["map@hill_campus.map_screen"]
        signIn = controls[2]["sign_in@hill_campus.sign_in_link_screen"]
        self.assertEqual("(not ((#title_text = 'Hill Campus Map') or (#title_text = 'Hill School Sign-In Link')))",
                         vanilla["bindings"][1]["source_property_name"])
        self.assertEqual("(#title_text = 'Hill Campus Map')", campus["bindings"][1]["source_property_name"])
        self.assertEqual("(#title_text = 'Hill School Sign-In Link')", signIn["bindings"][1]["source_property_name"])
        for child in (vanilla, campus, signIn):
            self.assertEqual({"binding_name": "#title_text", "binding_type": "global"}, child["bindings"][0])
            self.assertEqual("#visible", child["bindings"][1]["target_property_name"])
        self.assertNotIn("third_party_server_screen", hook)  # Vanilla Escape / gamepad Back mappings survive.

    def testSignInLinkScreenFeedsTheNativeQrFromTheGlobalFormTextAndLayersTheButtonImage(self):
        dialog = self.screen["sign_in_link_screen@common_dialogs.main_panel_no_buttons"]
        self.assertEqual("#title_text", dialog["$text_name"])
        self.assertEqual(["100% - 4px", "100% - 4px"], dialog["size"])
        self.assertEqual([480, 280], dialog["max_size"])
        qrArea = self.screen["sign_in_link_qr_area"]
        self.assertEqual(["48%", "100%x"], qrArea["size"])  # Square, so the native QR keeps its modules square.
        border, native, image = [next(iter(control.values())) for control in qrArea["controls"]]
        self.assertEqual("textures/ui/White", border["texture"])
        self.assertEqual("qr_code_renderer", native["renderer"])
        self.assertEqual([{"binding_name": "#form_text", "binding_name_override": "#qr_code_content"}],
                         native["bindings"])  # Global binding, like vanilla xbl_console_qr_signin.
        self.assertEqual([1, 2, 3], [border["layer"], native["layer"], image["layer"]])
        self.assertEqual("form_buttons", image["collection_name"])
        self.assertEqual(0, image["controls"][0]["qr_image"]["collection_index"])
        self.assertTrue(image["controls"][0]["qr_image"]["keep_ratio"])
        imageBindings = image["controls"][0]["qr_image"]["bindings"]
        self.assertEqual({"binding_type": "collection_details", "binding_collection_name": "form_buttons"},
                         imageBindings[0])
        self.assertEqual(["#texture", "#texture_file_system"],
                         [binding["binding_name_override"] for binding in imageBindings[1:3]])
        self.assertEqual("(not ((#texture = '') or (#texture = 'loading')))", imageBindings[3]["source_property_name"])

    def testSignInLinkScreenKeepsTheVanillaCopyButtonOnCollectionIndexZero(self):
        steps = self.screen["sign_in_link_steps"]["controls"]
        copySlot = next(control["copy_slot"] for control in steps if "copy_slot" in control)
        self.assertEqual("form_buttons", copySlot["collection_name"])
        self.assertEqual(30, copySlot["size"][1])
        copyButton = copySlot["controls"][0]["copy@hill_campus.form_button"]
        self.assertEqual(0, copyButton["collection_index"])
        texts = [next(iter(control.values())).get("text") for control in steps]
        self.assertIn("1. Scan the QR code with your phone camera.", texts)
        self.assertIn("Playing on this phone or tablet? Choose Copy sign-in link.", texts)

    def testTextureReferencesAreAllPresentAndBackHasTheFinalIndex(self):
        for name in ("central_map", "north_map", "map_pin", "map_pin_hover", "screen_background"):
            self.assertIn(f"textures/hill175/{name}.png", self.files)
        controls = self.screen["map_screen"]["controls"]
        back = controls[-2]["back_slot"]
        self.assertEqual("form_buttons", back["collection_name"])
        self.assertEqual(36, back["controls"][0]["back@hill_campus.form_button"]["collection_index"])
        self.assertEqual("button.menu_exit", controls[3]["close@common_buttons.light_text_button"]["$pressed_button_name"])

    def testPinsShowTheirBuildingNameOnNativeHoverAndControllerFocus(self):
        pin = self.screen["map_pin@hill_campus.form_button"]
        self.assertEqual("none", pin["$button_text_binding_type"])
        self.assertEqual("hill_campus.pin_state", pin["$button_state_panel"])
        tooltip = self.screen["pin_state"]["controls"][1]["building_name"]
        self.assertEqual("($hover_state or $pressed_state)", tooltip["visible"])
        self.assertEqual("$button_tts_header", tooltip["controls"][1]["name"]["text"])

    def testPackIsRepeatableAndContainsItsCatalogProvenance(self):
        with tempfile.TemporaryDirectory() as temporary:
            first, second = [Path(temporary) / filename for filename in ("first.mcpack", "second.mcpack")]
            packager.package(packager.defaultCatalog, first)
            packager.package(packager.defaultCatalog, second)
            self.assertEqual(first.read_bytes(), second.read_bytes())
            with zipfile.ZipFile(first) as archive:
                self.assertEqual(self.metadata, json.loads(archive.read("hill-campus-map.json")))
                self.assertIn("ui/_ui_defs.json", archive.namelist())
                self.assertIsNone(archive.testzip())


if __name__ == "__main__":
    unittest.main()
