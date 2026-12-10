#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["Pillow>=11,<12", "PyYAML>=6,<7"]
# ///
"""Build the optional Bedrock campus map pack from the same official map and destinations Java uses.

Run: uv run --script ops/package-bedrock-ui.py --map-assets plugins/Hill175/gallery-assets
The map assets folder holds campus-map.png, campus-map-labels.json and campus-map-source.json, the files the
Java server serves from plugins/Hill175/gallery-assets. Destination order, numbers, names and availability come
from src/main/resources/campus-map-destinations.json, so button i of the Bedrock form is pin i on the map and
destination i in the Java building list. The Close button follows the last destination.
Install the resulting .mcpack in plugins/Geyser-Spigot/packs/, then restart Geyser.
Generated PNGs and archives remain in build/; only source assets belong in Git.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import io
from itertools import combinations
import json
import math
from pathlib import Path
import zipfile

from PIL import Image, ImageDraw, ImageFont
import yaml

projectRoot = Path(__file__).resolve().parents[1]
sourceRoot = projectRoot / "server-assets/hill-bedrock-ui"
defaultCatalog = projectRoot / "src/main/resources/hill-buildings.yml"
defaultDestinations = projectRoot / "src/main/resources/campus-map-destinations.json"
defaultMapAssets = projectRoot / "runtime/hill175-bedrock-sim/plugins/Hill175/gallery-assets"
mapTitle = "Hill Campus Map"
closeLabel = "Close"
instructions = "Choose a number or a name to travel there."
# The label manifest describes the full map in a 360 by 360 grid of 9 pixel rows (see CampusMapLabels.java).
labelSpace = 360
rowHeight = 9
mapTextureSize = 1024
maxPinPadding = 6.0
listRowHeight = 32
tooltipWidth = 180
# Two school map numbers that share one measured catalog building (see CampusMapLabels.destinationBuilding).
sharedComplexes = {(4, "athey-dining"), (13, "mercer-sweeney")}


@dataclass(frozen=True)
class Destination:
    number: int
    name: str
    buildingId: str | None
    unavailableReason: str | None

    @property
    def available(self) -> bool:
        return self.unavailableReason is None

    @property
    def label(self) -> str:
        """The button text: identical to CampusMapLabels.Destination.menuLabel() on the Java side."""
        return f"{self.number}. {self.name}" + ("" if self.available else " (outside campus)")


@dataclass(frozen=True)
class MapLabel:
    number: int
    bounds: tuple[int, int, int, int]
    center: tuple[float, float]


def isInteger(value) -> bool:
    return type(value) is int


def requireText(value, name: str, limit: int) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > limit:
        raise ValueError(f"Invalid {name}.")
    return value


def readJson(path: Path) -> dict:
    if not path.is_file():
        raise ValueError(f"Required input is missing: {path}")
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as error:
        raise ValueError(f"{path.name} is not valid JSON.") from error
    if not isinstance(value, dict):
        raise ValueError(f"{path.name} must hold a JSON object.")
    return value


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def readCatalog(catalogPath: Path) -> dict[str, int]:
    """Measured building IDs and their school map numbers, used only to check the destination list."""
    catalog = yaml.safe_load(catalogPath.read_text(encoding="utf-8"))
    if catalog.get("coordinate-frame") != "hill-local-east-south-2x":
        raise ValueError("The map requires the measured Hill east/south coordinate frame.")
    numbers = {buildingId: int(value["map-number"]) for buildingId, value in catalog["buildings"].items()}
    if not numbers or len(set(numbers.values())) != len(numbers):
        raise ValueError("The map requires a nonempty catalog with unique map numbers.")
    return numbers


def readDestinations(destinationsPath: Path, catalog: dict[str, int]) -> list[Destination]:
    """The official destinations in Java order (ascending number), validated like CampusMapLabels.readDestinations."""
    data = readJson(destinationsPath)
    if data.get("schema") != 1:
        raise ValueError("Unsupported campus destination schema.")
    values = data.get("destinations")
    if not isinstance(values, list) or not values:
        raise ValueError("Campus destinations cannot be empty.")
    destinations = [readDestination(value, catalog) for value in values]
    if len({destination.number for destination in destinations}) != len(destinations):
        raise ValueError("Duplicate campus destination number.")
    return sorted(destinations, key=lambda destination: destination.number)


def readDestination(value, catalog: dict[str, int]) -> Destination:
    if not isinstance(value, dict):
        raise ValueError("Expected an object for a destination.")
    number = value.get("number")
    if not isInteger(number) or not 1 <= number <= 99:
        raise ValueError("Invalid campus destination number.")
    name = requireText(value.get("name"), "destination name", 160)
    available = value.get("available", True)
    if not isinstance(available, bool):
        raise ValueError(f"Destination {number} availability must be true or false.")
    if not available:
        return unavailableDestination(value, number, name)
    if "unavailableReason" in value:
        raise ValueError(f"Available destination {number} cannot have an unavailable reason.")
    if not isInteger(value.get("x")) or not isInteger(value.get("z")):
        raise ValueError(f"Destination {number} needs whole number coordinates.")
    return Destination(number, name, destinationBuilding(value, number, catalog), None)


def unavailableDestination(value: dict, number: int, name: str) -> Destination:
    if any(key in value for key in ("x", "z", "buildingId")):
        raise ValueError(f"Unavailable destination {number} cannot contain a teleport target.")
    return Destination(number, name, None, requireText(value.get("unavailableReason"), "unavailable reason", 300))


def destinationBuilding(value: dict, number: int, catalog: dict[str, int]) -> str | None:
    if "buildingId" not in value:
        return None
    buildingId = requireText(value["buildingId"], "building ID", 120)
    if buildingId not in catalog:
        raise ValueError(f"Unknown campus building ID: {buildingId}")
    if catalog[buildingId] != number and (number, buildingId) not in sharedComplexes:
        raise ValueError(f"Building ID {buildingId} does not match school map number {number}.")
    return buildingId


def readLabels(labelsPath: Path) -> tuple[dict[int, MapLabel], dict]:
    """Click regions of the full map, validated like CampusMapLabels.readView. Returns the labels and the manifest."""
    manifest = readJson(labelsPath)
    if manifest.get("schema") != 1:
        raise ValueError("Unsupported campus label schema.")
    if manifest.get("width") != labelSpace or manifest.get("rowHeight") != rowHeight:
        raise ValueError("Unexpected campus image label grid.")
    full = (manifest.get("views") or {}).get("full")
    if not isinstance(full, dict) or full.get("height") != labelSpace or not isinstance(full.get("labels"), list):
        raise ValueError("The labels must describe the full school map.")
    labels: dict[int, MapLabel] = {}
    for value in full["labels"]:
        label = readLabel(value)
        if label.number in labels:
            raise ValueError("Duplicate school map label number.")
        labels[label.number] = label
    for first, second in combinations(labels.values(), 2):
        if overlaps(first.bounds, second.bounds):
            raise ValueError("School map click regions overlap.")
    return labels, manifest


def readLabel(value) -> MapLabel:
    if not isinstance(value, dict) or not isInteger(value.get("number")):
        raise ValueError("Invalid school map label.")
    bounds = value.get("bounds")
    if not isinstance(bounds, list) or len(bounds) != 4 or not all(isInteger(edge) for edge in bounds):
        raise ValueError("A label needs four pixel bounds.")
    left, top, right, bottom = bounds
    isInside = 0 <= left < right <= labelSpace and 0 <= top < bottom <= labelSpace
    if not isInside or top % rowHeight or bottom % rowHeight:
        raise ValueError("Invalid school map label bounds.")
    center = (value.get("centerX"), value.get("centerY"))
    if not all(isinstance(axis, (int, float)) and math.isfinite(axis) for axis in center):
        raise ValueError("Invalid school map label center.")
    if not (left <= center[0] < right and top <= center[1] < bottom):
        raise ValueError("School map label center is outside its click region.")
    return MapLabel(value["number"], (left, top, right, bottom), (float(center[0]), float(center[1])))


def overlaps(first, second) -> bool:
    return not (first[2] <= second[0] or second[2] <= first[0] or first[3] <= second[1] or second[3] <= first[1])


def checkLabelsMatchDestinations(destinations: list[Destination], labels: dict[int, MapLabel]):
    wanted, drawn = {destination.number for destination in destinations}, set(labels)
    if wanted != drawn:
        raise ValueError("School map labels do not match the destinations: no label for "
                         f"{sorted(wanted - drawn)}, no destination for {sorted(drawn - wanted)}.")


def readMapImage(assets: Path, labelManifest: dict) -> tuple[Image.Image, str]:
    """The official full map, checked against its source record so the label positions still apply to it."""
    path = assets / "campus-map.png"
    if not path.is_file():
        raise ValueError(f"Required input is missing: {path}")
    data = path.read_bytes()
    record = (readJson(assets / "campus-map-source.json").get("images") or {}).get("campus-map.png")
    if not isinstance(record, dict) or record.get("sha256") != sha256(data):
        raise ValueError("campus-map.png does not match campus-map-source.json.")
    image = Image.open(io.BytesIO(data))
    image.load()
    if list(image.size) != record.get("pixels"):
        raise ValueError("campus-map.png has unexpected dimensions.")
    if image.width != image.height:
        raise ValueError("The label grid is square, so campus-map.png must be square to keep pins aligned.")
    checkPack(assets, labelManifest)
    return image.convert("RGB"), sha256(data)


def checkPack(assets: Path, labelManifest: dict):
    """When the Java resource pack sits beside the map, its SHA1 must be the one the labels were made for."""
    pack = assets / "campus-pack.zip"
    if pack.is_file() and hashlib.sha1(pack.read_bytes()).hexdigest() != labelManifest.get("packSha1"):
        raise ValueError("Campus image labels and resource pack do not match.")


def mapTexture(image: Image.Image) -> Image.Image:
    return image.resize((mapTextureSize, mapTextureSize), Image.Resampling.LANCZOS)


def pinRectangles(labels: dict[int, MapLabel]) -> dict[int, tuple[float, float, float, float]]:
    """Pin areas in label pixels: each click region grown for touch, never overlapping another pin."""
    padding = {number: maxPinPadding for number in labels}

    def rectangle(number: int) -> tuple[float, float, float, float]:
        left, top, right, bottom = labels[number].bounds
        pad = padding[number]
        return (max(0.0, left - pad), max(0.0, top - pad), min(float(labelSpace), right + pad), min(float(labelSpace), bottom + pad))

    while True:
        crowded = [(first, second) for first, second in combinations(sorted(labels), 2)
                   if overlaps(rectangle(first), rectangle(second))]
        if not crowded:
            return {number: rectangle(number) for number in labels}
        adjustable = {number for pair in crowded for number in pair if padding[number] > 0}
        if not adjustable:
            raise ValueError("Cannot place non overlapping map pins.")
        for number in adjustable:
            padding[number] = max(0.0, padding[number] - 0.5)


def percent(value: float) -> str:
    return f"{value * 100:.5f}%"


def mapPinControls(destinations: list[Destination], rectangles: dict) -> dict:
    # A collection_panel passes each fixed collection_index to its button's collection_details binding.
    controls = []
    for index, destination in enumerate(destinations):
        left, top, right, bottom = [edge / labelSpace for edge in rectangles[destination.number]]
        pinType = "map_pin" if destination.available else "map_pin_unavailable"
        controls.append({f"pin{index}@hill_campus.{pinType}": {
            "collection_index": index, "$button_text": "", "$button_tts_header": destination.label,
            "$focus_id": f"hillPin{index}",
            "$tooltip_offset": [0 if (left + right) / 2 < 0.5 else 16 - tooltipWidth, 14 if (top + bottom) / 2 < 0.6 else -34],
            "$focus_override_right": f"hillList{index}",
            "size": [percent(right - left), percent(bottom - top)],
            "offset": [percent(left), percent(top)]}})
    return {"type": "collection_panel", "size": ["100%", "100%"], "collection_name": "form_buttons", "controls": controls}


def listControls(destinations: list[Destination]) -> dict:
    controls = []
    for index, destination in enumerate(destinations):
        controls.append({f"building{index}@hill_campus.list_button": {
            "collection_index": index, "$button_tts_header": destination.label,
            "size": ["100% - 3px", listRowHeight], "offset": [0, index * listRowHeight],
            "$focus_id": f"hillList{index}", "$focus_override_left": f"hillPin{index}",
            "$focus_override_up": f"hillList{index - 1}" if index else "hillCloseButton",
            "$focus_override_down": f"hillList{index + 1}" if index + 1 < len(destinations) else "hillCloseButton",
            "$button_focus_precedence": 10 if index == 0 else 0}})
    return {"type": "collection_panel", "size": ["100%", len(destinations) * listRowHeight],
            "anchor_from": "top_left", "anchor_to": "top_left", "collection_name": "form_buttons",
            "controls": controls}


def findControl(controls: list, name: str) -> dict:
    """The properties of the child whose name, ignoring any @base, is the given name."""
    for control in controls:
        for key, value in control.items():
            if key.split("@")[0] == name:
                return value
    raise ValueError(f"The pack screen has no {name} control.")


def placeCloseButton(screen: dict, closeIndex: int):
    # The Close button must sit in a form_buttons collection panel, or Bedrock ignores its index and shows button 0.
    slot = findControl(screen["map_screen"]["controls"], "close_slot")
    button = findControl(slot["controls"], "close_button")
    button["collection_index"] = closeIndex
    button["$focus_override_up"] = f"hillList{closeIndex - 1}"


def packVersion(manifest: dict) -> str:
    header, modules = manifest["header"]["version"], [module["version"] for module in manifest["modules"]]
    if any(version != header for version in modules):
        raise ValueError("The pack header and module versions must match so clients re-download the pack.")
    return ".".join(str(part) for part in header)


def sourceFiles() -> dict[str, bytes]:
    return {path.relative_to(sourceRoot).as_posix(): path.read_bytes()
            for path in sourceRoot.rglob("*.json")}


def signInTilePanel(side: int, title: str, *otherTitles: str) -> dict:
    # Four quiet modules outside the QR on every edge, independent of GUI scale.
    span = side + 8
    controls = []
    for y in range(0, side, 2):
        for x in range(0, side, 2):
            index = (y // 2) * (side // 2) + x // 2
            # Each UTF8 section sign takes two bytes, followed by one ASCII hex digit.
            end = len("Scan") + (index + 1) * 3
            digit = f"(('%.{end}s' * #form_text) - ('%.{end - 1}s' * #form_text))"
            controls.append({f"tile_{index}@hill_campus.sign_in_tile": {
                "size": [percent(2 / span)] * 2,
                "offset": [percent((x + 4) / span), percent((y + 4) / span)],
                "bindings": [{"binding_name": "#form_text"},
                             {"binding_type": "view", "source_property_name": f"('textures/hill175/qr/tile_' + {digit})",
                              "target_property_name": "#texture"}]}})
    visible = f"(#title_text = '{title}')"
    for otherTitle in otherTitles:
        visible = f"({visible} or (#title_text = '{otherTitle}'))"
    return {"type": "panel", "size": ["100%", "100%"], "layer": 2,
            "bindings": [{"binding_name": "#title_text"},
                         {"binding_type": "view", "source_property_name": visible,
                          "target_property_name": "#visible"}], "controls": controls}


def signInTileTextures() -> dict[str, bytes]:
    textures = {}
    for tile in range(16):
        image = Image.new("RGB", (2, 2))
        image.putdata([(0, 0, 0) if tile & (1 << bit) else (255, 255, 255) for bit in range(4)])
        textures[f"textures/hill175/qr/tile_{tile:x}.png"] = pngBytes(image.resize((16, 16), Image.Resampling.NEAREST))
    return textures


def buildFiles(destinationsPath: Path, mapAssets: Path, catalogPath: Path) -> tuple[dict[str, bytes], dict, Image.Image]:
    destinations = readDestinations(destinationsPath, readCatalog(catalogPath))
    labels, labelManifest = readLabels(mapAssets / "campus-map-labels.json")
    checkLabelsMatchDestinations(destinations, labels)
    image, imageHash = readMapImage(mapAssets, labelManifest)
    rectangles = pinRectangles(labels)
    files = sourceFiles()
    version = packVersion(json.loads(files["manifest.json"]))
    screen = json.loads(files["ui/hill_campus.json"])
    screen["sign_in_tile"] = {"type": "image", "keep_ratio": False, "bilinear": False,
                              "anchor_from": "top_left", "anchor_to": "top_left"}
    screen["sign_in_small_tiles"] = signInTilePanel(44, "Hill School Sign In QR", "Personal Campus Download QR")
    screen["sign_in_large_tiles"] = signInTilePanel(84, "Hill School Sign In QR Code", "Personal Campus Download QR Code")
    files.update(signInTileTextures())
    texture = mapTexture(image)
    files["textures/hill175/official_map.png"] = pngBytes(texture)
    screen["map_hit_targets"] = mapPinControls(destinations, rectangles)
    screen["building_list"] = listControls(destinations)
    placeCloseButton(screen, len(destinations))
    files["ui/hill_campus.json"] = jsonBytes(screen)
    files.update(pinTextures())
    files["textures/hill175/screen_background.png"] = pngBytes(Image.new("RGB", (4, 4), (17, 33, 48)))
    metadata = {"title": mapTitle, "packVersion": version, "instructions": instructions, "closeLabel": closeLabel,
                "closeIndex": len(destinations), "textureSize": mapTextureSize, "labelSpace": labelSpace,
                "destinationsSha256": sha256(destinationsPath.read_bytes()),
                "labelsSha256": sha256((mapAssets / "campus-map-labels.json").read_bytes()),
                "mapImageSha256": imageHash, "catalogSha256": sha256(catalogPath.read_bytes()),
                "buttons": buttonRows(destinations, labels, rectangles)}
    files["hill-campus-map.json"] = jsonBytes(metadata)
    return files, metadata, texture


def buttonRows(destinations: list[Destination], labels: dict, rectangles: dict) -> list[dict]:
    return [{"index": index, "number": destination.number, "name": destination.name, "label": destination.label,
             "available": destination.available, "buildingId": destination.buildingId,
             "labelBoundsPx": list(labels[destination.number].bounds),
             "labelCenterPx": list(labels[destination.number].center),
             "pinRectPx": list(rectangles[destination.number]),
             "pin": pinFractions(rectangles[destination.number])}
            for index, destination in enumerate(destinations)]


def pinFractions(rectangle: tuple[float, float, float, float]) -> dict:
    left, top, right, bottom = [edge / labelSpace for edge in rectangle]
    return {"left": left, "top": top, "width": right - left, "height": bottom - top}


def font(size: int):
    for filename in ("C:/Windows/Fonts/arial.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"):
        if Path(filename).is_file():
            return ImageFont.truetype(filename, size)
    return ImageFont.load_default(size=size)


def pngBytes(image: Image.Image) -> bytes:
    buffer = io.BytesIO()
    image.save(buffer, format="PNG", optimize=True)
    return buffer.getvalue()


def pinTexture(fill: tuple, outline: tuple | None) -> bytes:
    image = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    if outline is not None:
        ImageDraw.Draw(image).rounded_rectangle((2, 2, 61, 61), radius=20, fill=fill, outline=outline, width=5)
    return pngBytes(image)


def pinTextures() -> dict[str, bytes]:
    """Pins stay invisible until touched, so the printed numbers of the official map remain readable."""
    return {"textures/hill175/map_pin.png": pinTexture((0, 0, 0, 0), None),
            "textures/hill175/map_pin_hover.png": pinTexture((255, 205, 60, 130), (255, 255, 255, 235)),
            "textures/hill175/map_pin_unavailable.png": pinTexture((40, 48, 56, 120), (150, 160, 168, 150)),
            "textures/hill175/map_pin_unavailable_hover.png": pinTexture((70, 78, 86, 150), (200, 208, 214, 220))}


def jsonBytes(value: dict) -> bytes:
    return (json.dumps(value, indent=2, ensure_ascii=False) + "\n").encode("utf-8")


def preview(metadata: dict, texture: Image.Image) -> Image.Image:
    """An authoring preview only; native Bedrock rendering still requires manual review."""
    image = Image.new("RGB", (1440, 900), (17, 33, 48))
    draw = ImageDraw.Draw(image)
    draw.text((30, 22), mapTitle, font=font(32), fill="white")
    draw.text((30, 67), "Tap a numbered spot on the map or a name in the list.", font=font(20), fill=(185, 207, 221))
    side, origin = 760, (40, 100)
    image.paste(texture.resize((side, side)), origin)
    drawPreviewPins(draw, metadata, origin, side)
    drawPreviewList(draw, metadata)
    draw.rounded_rectangle((30, 866, 180, 896), radius=5, fill=(231, 232, 224))
    draw.text((105, 881), closeLabel, anchor="mm", font=font(20), fill=(17, 33, 48))
    draw.text((1400, 881), instructions, anchor="rm", font=font(20), fill=(185, 207, 221))
    return image


def drawPreviewPins(draw: ImageDraw.ImageDraw, metadata: dict, origin: tuple, side: int):
    for button in metadata["buttons"]:
        pin = button["pin"]
        x, y = origin[0] + pin["left"] * side, origin[1] + pin["top"] * side
        color = (255, 205, 60) if button["available"] else (150, 160, 168)
        draw.rectangle((x, y, x + pin["width"] * side, y + pin["height"] * side), outline=color, width=2)


def drawPreviewList(draw: ImageDraw.ImageDraw, metadata: dict):
    for index, button in enumerate(metadata["buttons"][:12]):
        top = 100 + index * 60
        draw.rounded_rectangle((850, top, 1407, top + 54), radius=4, fill=(224, 229, 224))
        words, lines = button["label"].split(), [""]
        for word in words:
            if len(lines[-1] + word) > 48: lines.append("")
            lines[-1] += word + " "
        draw.multiline_text((866, top + 8), "\n".join(lines), font=font(19), fill=(17, 33, 48), spacing=3)
    draw.text((1000, 830), f"Scroll for all {len(metadata['buttons'])} destinations", font=font(20), fill=(185, 207, 221))


def package(destinationsPath: Path, mapAssets: Path, catalogPath: Path, outputPath: Path) -> dict:
    files, metadata, texture = buildFiles(destinationsPath, mapAssets, catalogPath)
    outputPath.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(outputPath, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in sorted(files.items()):
            member = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            member.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(member, data)
    previewPath = outputPath.with_suffix(".preview.png")
    preview(metadata, texture).save(previewPath)
    outputPath.with_suffix(".mapping.json").write_bytes(jsonBytes(metadata))
    return {"archive": str(outputPath), "sha256": hashlib.sha256(outputPath.read_bytes()).hexdigest(),
            "bytes": outputPath.stat().st_size, "version": metadata["packVersion"],
            "preview": str(previewPath), "buttons": len(metadata["buttons"]), "pins": len(metadata["buttons"]),
            "closeIndex": metadata["closeIndex"], "mapImageSha256": metadata["mapImageSha256"],
            "destinationsSha256": metadata["destinationsSha256"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--map-assets", type=Path, default=defaultMapAssets,
                        help="folder with campus-map.png, campus-map-labels.json and campus-map-source.json "
                             "(on the server: plugins/Hill175/gallery-assets)")
    parser.add_argument("--destinations", type=Path, default=defaultDestinations)
    parser.add_argument("--catalog", type=Path, default=defaultCatalog)
    parser.add_argument("--output", type=Path, default=projectRoot / "build/bedrock-ui/hill-campus-ui.mcpack")
    options = parser.parse_args()
    print(json.dumps(package(options.destinations, options.map_assets, options.catalog, options.output), indent=2))
