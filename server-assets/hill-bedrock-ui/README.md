# Hill campus Bedrock UI

Build from the repository root with `uv run --script ops/package-bedrock-ui.py`.
The generated pack, coordinate mapping and authoring preview go to `build/bedrock-ui/`.
PNG textures and the `.mcpack` are generated files; they are not checked into Git.

Install `hill-campus-ui.mcpack` in the local server's `plugins/Geyser-Spigot/packs/`
directory, restart Geyser, and reconnect the Bedrock client. Geyser offers the pack
during login. `force-resource-packs: true` in Geyser's config requires acceptance;
leave it `false` to allow the ordinary named-button form when a player declines.
The server's building catalog and the pack's catalog must be identical. Rebuild
after changing `hill-buildings.yml`, and bump both manifest versions before
distributing a changed pack to clients that have cached an earlier version.

Only a SimpleForm with the exact title `Hill Campus Map` selects this layout.
Other SimpleForms still instantiate `server_form.long_form`. Only a CustomForm with
the exact title `Hill School Sign-In Link` selects the sign-in screen below; every
other CustomForm keeps the vanilla `server_form.custom_form` layout. Escape, controller Back, and the visible X close the
form through the vanilla `button.menu_exit` action. Every pin and named button
uses the original `button.form_button_click`, `form_buttons` collection and
`collection_index`. The final index is the Back button. Buttons are sorted by
`map-number`, then `name`, exactly as in `BuildingCatalog`.
Pin hover and controller focus show the full building name using the vanilla
button hover state; screen-reader headers also use the full name.

The chart uses the measured bounds and names in `src/main/resources/hill-buildings.yml`,
the same input as `CampusChartMapRenderer`. The palette follows that renderer.
Crowded pins are separated with leader lines to their measured footprint centers.
The athletics inset has its own labeled extent. The source metadata retains
draft/approximate labels. This is a schematic location map, not a claim that the
campus exterior is complete. The PNG preview checks authoring layout; native
Bedrock touch/controller behavior must still be smoke tested in the client.

## Sign-in QR screen

Bedrock players finish Microsoft sign-in by opening a long per-player URL; in link-only mode it is the
full `login.microsoftonline.com` authorize address, often 300 to 500 characters. The plugin shows it in a
Cumulus CustomForm titled `Hill School Sign-In Link`: element 0 is the instruction label and element 1 is
an input whose default text is the URL. That title is the contract with the Java side. If it changes
there, `custom_router` in `ui/hill_campus.json` must change with it, or the form silently falls back to the
vanilla layout.

`ui/server_form.json` routes the vanilla `custom_form` factory entry to `hill_campus.custom_router`, built
like `form_router`: the vanilla `server_form.custom_form` shows unless `#title_text` is the sign-in title,
in which case `hill_campus.sign_in_screen` shows. The screen keeps the vanilla dialog look
(`main_panel_no_buttons` with the title and X) and has two sides:

- Left, the QR column: a white quiet zone image (`textures/ui/White`), the native `qr_code_renderer` and the
  caption "Scan with your phone camera". It is 45% of the dialog width, never under 140 GUI units, and
  always square (`100%x`). The QR panels name the `custom_form` collection and the QR controls use
  `collection_index` 1 with the `#custom_input_text` binding renamed to `#qr_code_content`, so the QR
  always encodes the text of element 1. Each bound control also carries the `collection_details` binding,
as the map buttons do, so Bedrock resolves its `collection_index`.
- Right, the unchanged vanilla scrolling form (`server_form.custom_form_panel`): the instructions, the
  copyable field and Submit all keep working.

The dialog is the screen minus 4 units, capped at 480 by 280, so wide 16:9 PCs and 4:3 tablets (GUI only
about 320 units wide) both fit.

Vanilla `server_form.custom_input` sets `$max_text_edit_length` to 100, which truncated the URL so it could
not be copied. `ui/server_form.json` overrides only that variable with 2048 for every CustomForm text field;
the rest of the control still merges from vanilla.

The QR renderer, the collection binding and the vanilla override merge are Bedrock client behavior that
this repository cannot test; confirm them on a Bedrock phone or tablet and on a PC client. The vanilla
references are Mojang's `xbl_console_qr_signin.json`, `beta_feedback_qr.json` and
`playfab_sign_in_conflict_help_qr.json`.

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
