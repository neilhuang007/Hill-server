# Hill campus Bedrock UI

The pack adds scannable QR codes to the Bedrock sign-in and private campus download forms
(see the last section), and turns the form titled `Hill Campus Map` into the same school map Java
players see: the official illustrated map with a tappable area on every printed number, and the destination list
beside it. Java and Bedrock share one destination model, `src/main/resources/campus-map-destinations.json`
(51 destinations, ordered by number). Button `i` of the form, pin `i` on the map and list entry `i` are
destination `i`, and Close is the button after the last destination. Names, numbers and the
`(outside campus)` suffix match the Java building list exactly. Choosing a destination runs the same
server code on both editions, and an outside campus destination sends the same message.

Build from the repository root:

```
uv run --script ops/package-bedrock-ui.py --map-assets plugins/Hill175/gallery-assets
```

`--map-assets` is the folder with `campus-map.png`, `campus-map-labels.json` and
`campus-map-source.json`, the same files the server uses for the Java dialog. It defaults to the local
simulator copy under `runtime/hill175-bedrock-sim/plugins/Hill175/gallery-assets`. The builder fails when
the labels and destinations disagree, when the image does not match its source record or is not square,
when the labels belong to a different Java resource pack, or when the manifest versions differ.
The generated pack, coordinate mapping and authoring preview go to `build/bedrock-ui/`.
PNG textures and the `.mcpack` are generated files; they are not checked into Git.

Install `hill-campus-ui.mcpack` in the server's `plugins/Geyser-Spigot/packs/` directory, restart
Geyser, and reconnect the Bedrock client. Geyser offers the pack during login.
`force-resource-packs: true` in Geyser's config requires acceptance; leave it `false` to allow the
ordinary named-button form when a player declines. In that case the same form is a plain list with the
same labels in the same order. Bump both manifest versions (currently 1.2.6) before distributing a
changed pack to clients that have cached an earlier version.

The pack customizes the campus map, sign-in QR and campus download QR SimpleForms.
Other SimpleForms and all CustomForms use their vanilla layouts. Both the map pins and the list
use indexed children of a native `collection_panel` bound to `form_buttons`. The map image is a separate layer below those controls. Players can close the form with Escape, controller Back or the X.

The map texture is `campus-map.png` scaled to 1024 by 1024. Pins use the click regions from
`campus-map-labels.json`, the same regions Java makes clickable, grown by up to six label pixels for
touch and shrunk where neighbours would overlap. The map image and the pin collection share the same
center and square size. Both take their side length from the height of the map area, keeping each pin
on its printed number. Pins are invisible until touched or
focused, so the printed numbers stay readable; hover and controller focus show the destination label and
highlight the number. Outside campus destinations are dimmed. The PNG preview checks authoring layout;
native Bedrock touch and controller behavior must still be smoke tested in the client.

## Sign-in and campus download QR screens

The plugin computes the QR matrix for the player's exact URL and sends it in the SimpleForm body.
Each Bedrock color code following `Scan` carries a hexadecimal digit for a two by two square of
modules, from the top left across each row. A color reset precedes the rest of the instructions.
Players using the vanilla form see instructions and the Copy button.

The pack selects a 44-module panel for `Hill School Sign In QR` or `Personal Campus Download QR`,
and an 84-module panel for the corresponding titles ending in `QR Code`.
The packager positions sixteen possible local tile textures within
a white quiet zone four modules wide. Each image reads its digit from the native form body. The
first button opens the vanilla text field with the complete link. Links exceeding the larger
panel open that copy form directly. The held map also carries the sign-in QR. The download QR is
shown only after accepting the download terms, and uses the same private, 15-minute link as the copy form.

Vanilla `server_form.custom_input` sets `$max_text_edit_length` to 100. The override raises it to
2048 so players can select and copy long links. A native client check should include a phone scan
of the popup after accepting the updated pack.

Primary API/layout references:

- [Mojang vanilla server forms](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/server_form.json)
- [Mojang Xbox sign-in QR screen](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/xbl_console_qr_signin.json)
- [Mojang feedback QR screen](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/beta_feedback_qr.json)
- [Mojang dialog templates](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/ui_template_dialogs.json)
- [Mojang common button controls](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/ui_common.json)
- [Mojang static collection indexes](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/ui/store_common.json)
- [Floodgate public forms API](https://github.com/GeyserMC/Floodgate/blob/master/api/src/main/java/org/geysermc/floodgate/api/FloodgateApi.java)
- [Cumulus public form builders](https://github.com/GeyserMC/Cumulus/tree/master/src/main/java/org/geysermc/cumulus/form)
- [Geyser resource packs](https://geysermc.org/wiki/geyser/packs/)
