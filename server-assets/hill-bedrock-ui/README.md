# Hill campus Bedrock UI

The pack turns the Bedrock form titled `Hill School Sign-In Link` into a sign-in screen with a scannable
QR code (see the last section), and the form titled `Hill Campus Map` into the same school map Java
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
same labels in the same order. Bump both manifest versions (currently 1.2.1) before distributing a
changed pack to clients that have cached an earlier version.

The pack customizes the SimpleForms titled `Hill Campus Map` and `Hill School Sign-In Link`.
Other SimpleForms and all CustomForms use their vanilla layouts. Both the map pins and the list
use the same native button index. Players can close the form with Escape, controller Back or the X.

The map texture is `campus-map.png` scaled to 1024 by 1024. Pins use the click regions from
`campus-map-labels.json`, the same regions Java makes clickable, grown by up to three label pixels for
touch and shrunk where neighbours would overlap. The map is drawn in a square panel (`100%y` width), so
percent placed pins stay on their numbers on every screen shape. Pins are invisible until touched or
focused, so the printed numbers stay readable; hover and controller focus show the destination label and
highlight the number. Outside campus destinations are dimmed. The PNG preview checks authoring layout;
native Bedrock touch and controller behavior must still be smoke tested in the client.

## Sign-in QR screen

Bedrock players finish Microsoft sign-in by opening a long per-player URL; in link-only mode it is the
full `login.microsoftonline.com` authorize address, often 300 to 500 characters. The plugin shows it in a
Cumulus SimpleForm with this contract with the Java side:

- The title is exactly `Hill School Sign-In Link`. If it changes there, the `sign_in` child of `form_router`
  in `ui/hill_campus.json` must change with it, or the form silently falls back to the vanilla layout.
- The content text (`#form_text`) is exactly the sign-in URL and nothing else.
- There is exactly one button, index 0, with the text "Copy sign-in link". Its image is either a URL image
  (`https://.../auth/qr/<ticket>.png`, a black-on-white QR PNG with its own white border) or none.
- The CustomForm opened by that button uses the normal title `Hill School Sign In`, so it gets the plain
  vanilla layout. `ui/server_form.json` routes `custom_form` to `@server_form.custom_form`.

`form_router` has three children selected by `#title_text`: the map screen, `hill_campus.sign_in_link_screen`
for the sign-in title, and the vanilla `server_form.long_form` for every other title. The sign-in screen keeps
the vanilla dialog look (`main_panel_no_buttons` with the title and X). It is the screen minus 4 units,
capped at 480 by 280, so wide 16:9 PCs and 4:3 tablets (GUI only about 320 units wide) both fit. It has
two sides:

- Left, a square QR area (48% of the dialog width, height `100%x`) with three layers. Layer 1 is a white
  fill (`textures/ui/White`). Layer 2 is the native `qr_code_renderer`, inset 6 units, whose single binding
  renames the global `#form_text` to `#qr_code_content`. A global binding is the same kind vanilla's
  `xbl_console_qr_signin.json` uses for `#qr_code_content`. Layer 3 is the button image: a
  `form_buttons` collection panel holding an image with `collection_index` 0 and the vanilla button-image
  bindings (`#form_button_texture` and `#form_button_texture_file_system` renamed to `#texture` and
  `#texture_file_system`). It becomes visible only once the texture is neither empty nor `loading`, so the
  downloaded PNG covers the native QR as a second route as soon as it has loaded, and the native QR shows
  until then or when the form has no image.
- Right, three numbered steps, a smaller grey line pointing to the button, and the vanilla Copy button:
  `copy@hill_campus.form_button` with `collection_index` 0 inside a panel naming `form_buttons`. Its text
  comes from the collection ("Copy sign-in link"), and it keeps the original `button.form_button_click`
  action, so pressing it makes Java open the CustomForm with the selectable link.

The earlier version routed a CustomForm and fed the native renderer through a collection binding from the
input (`#custom_input_text` renamed to `#qr_code_content`). In a real Bedrock client its white border and
caption rendered, but the QR itself showed blank, which is why the link step is now a SimpleForm with a
global binding.

Vanilla `server_form.custom_input` sets `$max_text_edit_length` to 100, which truncated the URL so it could
not be copied. `ui/server_form.json` overrides only that variable with 2048 for every CustomForm text field;
the rest of the control still merges from vanilla.

The QR renderer, the URL image and the vanilla override merge are Bedrock client behavior that this
repository cannot test; confirm them on a Bedrock phone or tablet and on a PC client. The vanilla
references are Mojang's `xbl_console_qr_signin.json`, `beta_feedback_qr.json`,
`playfab_sign_in_conflict_help_qr.json` and the button image in `server_form.json`.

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
