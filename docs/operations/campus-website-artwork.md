# Campus website artwork

## Stoneborn artwork

The site includes HTML, CSS and JavaScript in the plugin JAR. Optional Stoneborn
artwork is prepared from the supplied
`reference/Stoneborn-1.20.2-1.21.11-V3.3.1.zip`; it remains outside Git. This is the
same archive currently listed for Minecraft 26.2 by the
[original STONEBORN project](https://modrinth.com/resourcepack/stoneborn).
STONEBORN is by Sindavar and is listed as all rights reserved. This local preview
keeps the archive and extracted artwork in operator-managed runtime storage. The
page credits Sindavar and links to the original project. Plain colors and borders
remain usable if artwork is absent.

With Python 3.11 or newer, Pillow and `fonttools[woff]` installed, from the checkout root:

```powershell
py ops/prepare-gallery-assets.py reference/Stoneborn-1.20.2-1.21.11-V3.3.1.zip --output runtime/server/plugins/Hill175/gallery-assets
```

The script prepares 30 fixed PNGs and a local Minecraft WOFF2 font. Uncropped PNGs are byte-identical to the ZIP;
cropped files preserve its original pixels. `asset-source.json` records the exact
source paths, crop bounds and resource-pack checksum. The HTTP service serves
only these named PNGs and `minecraft.woff2`; the source manifest and arbitrary files are unreachable.

All paths below are under `assets/minecraft/textures/`, except `pack.png`:

| Website artwork | Original file and use |
| --- | --- |
| Normal buttons | `gui/sprites/widget/button.png`; nine-slice borders 20/4/20/4 source pixels, displayed at 2× |
| Hover, selected and pressed buttons | `gui/sprites/widget/button_highlighted.png`; nine-slice borders 29/6/29/6, displayed at 2× |
| Disabled buttons | `gui/sprites/widget/button_disabled.png`; nine-slice borders 29/6/29/6, matching its metadata |
| Dividers | `gui/container/inventory.png`; top strip `(0,0,176,6)` and bottom `(0,162,176,166)` exclude inventory contents |
| Divider corners and center | X 0/12/72/104/164/176; original 8px corner caps and central ornament stay at 2×, plain fill stretches between them |
| Card and camera frames | `gui/sprites/widget/slot_frame.png`; nine-slice original border |
| Campus photograph frames | `gui/demo_background.png`; fixed corner and center crops at 2×, with only plain edge strips stretched |
| Crest | Original root `pack.png` |
| Forward and back arrows | `gui/sprites/widget/page_forward.png` and `page_backward.png` |
| Stone, wood and parchment | `gui/options_background.png`, `gui/hanging_signs/oak.png` crop `(1,6,15,15)`, `gui/book.png` crop `(40,20,145,160)` |

The pack supplies normal, highlighted and disabled button sprites; selected and
pressed states reuse its highlighted artwork. Button center slices explicitly use
`fill`; normal/hover/pressed centers retain the source RGB `(55,50,42)`, and the
disabled center uses `(21,19,16)`. The text layer sits above the full original sprite.

STONEBORN inherits Minecraft's Latin font. The preparer locates a local
Minecraft 1.21.11 client JAR in the standard Windows or Linux location, or accepts
`--minecraft-client <client.jar>`. `ops/gallery_minecraft_font.py` traces the actual
bitmap glyph pixel runs from `assets/minecraft/textures/font/ascii.png`,
`accented.png` and `nonlatin_european.png`, using their character maps, advances
and baselines in `assets/minecraft/font/include/default.json`. The resulting
`minecraft.woff2` contains 554 Latin and punctuation glyphs; it is served locally
as `font/woff2` and remains outside Git. Source bitmap hashes and the client hash
are recorded in `asset-source.json`. Labels remain ordinary accessible text.
