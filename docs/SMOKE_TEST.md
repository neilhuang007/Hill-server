# Hill: Minecraft Edition server smoke test

Run the shared-server checklist against Minecraft Java Edition 26.2. For a native 26.4 client, use the separate [Java-only runtime](operations/windows-assets.md#native-java-264); its worlds and installed plugins differ from the cross-play server.

The password steps below apply to controlled development mode. Microsoft SSO
requires a real Hill tenant; see the [IT setup guide](operations/microsoft-sso-setup.md).
Bedrock gameplay checks are automated through Geyser/Floodgate with the runner
below. Its isolated unsigned clients do not verify Xbox authentication or native
device rendering.
Deployment tools are in `ops/`; see the [source guide](operations/deployment.md).

## Automated checks

`ops/run-campus-recovery-smoke.py` checks scoped staff recovery through real Java
and Bedrock command clients in a disposable campus. It verifies confirmation,
exact area isolation, chest contents and the real five minute timer. See the
[shared campus guide](operations/shared-campus.md) for commands and installation.

The [player action map and recorded results](operations/player-experience-review.md)
separate remote baseline checks from the current local implementation. Use JDK 25
for `./gradlew.bat clean test jar`. Against the local development server:

```powershell
node ops/smoke-building-selection.mjs
node ops/smoke-player.mjs people-campus-template
```

`ops/run-bedrock-smoke.py` starts its own disposable loopback Paper/Geyser/Floodgate
server, runs `ops/smoke-bedrock.mjs`, and stops/restores it afterward. It does not
operate the Minecraft app or require manual player actions. See
[automated Bedrock checks](operations/bedrock-smoke.md) for setup and evidence limits.

## Authentication

1. Join the controlled development server using its configured address and port with a new offline nickname.
2. Confirm spawn in the pinned authentication lobby.
3. Confirm the title and chat instructions say to sign in.
4. Run `/register TestPassword123! TestPassword123!`; confirm the current Minecraft name is used automatically.
5. Confirm a temporary browser link appears.
6. Confirm the development identity adapter approves after approximately one second.
7. Confirm teleport to the exhibition hub and receipt of the Competition Compass and Rules book.
8. Disconnect and reconnect with the same nickname.
9. Confirm building/chat are blocked until authentication.
10. Confirm `/login WrongPassword` fails.
11. Confirm `/login TestPassword123!` succeeds.
12. Check `plugins/Hill175/competition-data.yml`; confirm only salt/hash fields exist and the plaintext password is absent.
13. Check `logs/latest.log` and `journalctl -u hill175`; confirm the password arguments are absent because `spigot.yml -> commands.log` is false.

## Entries and GUI

1. Right-click the Compass.
2. Create Journey; confirm the creation screen before allocation.
3. Confirm teleport to a 64x64 grass plot in Creative Mode.
4. Leave the plot boundary; confirm Adventure Mode with flight for exterior camera views within the viewing area.
5. Re-enter the owned plot; confirm Creative Mode returns.
6. Return to the hub and choose Place. On Bedrock, accept the campus UI pack and
   confirm the screen map offers clickable pins and building names. On Java,
   confirm the held map and building selector. Choose Build Here and confirm arrival
   beside the selected building in its private copy. Confirm inside/outside editing
   and the two-entry limit.
7. Try to create People as a third entry; confirm rejection.
8. Delete or switch one entry, then create People; confirm a private `hill_people_<entry>` world.
9. Open Visit Builds; confirm player-head entry cards and read-only visitor teleport.
10. Confirm the three category guides are Player entities (not armor stands), have floating titles plus `CLICK TO OPEN`, and do not remain listed in the player list.
11. Left-click and right-click each category guide; confirm each action opens exactly one category entry/creation GUI.
12. In an owned entry, confirm the hotbar contains Return to Hub, Camera, Rules, and Entry Controls, but no standalone Reset or Lock item.
13. Open Entry Controls; confirm Edit Details and submission controls are visible,
    with reset, delete, and category change inside Project Settings. Destructive
    actions require confirmation.
14. Reset an entry, leave its region, and re-enter it; confirm the owner returns to Creative Mode and may build. Repeat once while another reset request is attempted and confirm the second request is rejected until the first completes.

## Teams

1. Join and authenticate a second nickname.
2. As the first nickname, stand in an owned entry and run `/team invite <secondNickname>`.
3. As the second nickname, run `/team accept <firstNickname>`.
4. Confirm both players may build in the entry.
5. Confirm a third member cannot join.
6. Confirm a participant cannot join more than two entries or two entries in the same category.

## Protection

1. As an owner, place and break normal blocks inside the plot.
2. As a visitor, attempt break/place/bucket/entity interaction; confirm cancellation.
3. Place water and lava inside the plot; confirm flow stops at the region boundary.
4. Place fire with flint and steel; confirm the fire stays but does not spread or burn blocks.
5. Place TNT; attempt flint, redstone, fire, projectile, and explosion ignition; confirm no detonation.
6. Place an end crystal; strike it normally; confirm no explosion. Sneak-punch it; confirm safe removal.
7. Try living-mob spawn eggs and dispensers; confirm living mobs are removed/blocked.
8. Place armor stands, paintings, item frames, boats, and minecarts; confirm they work inside the plot.
9. Move a boat/minecart toward the plot boundary; confirm it cannot leave.
10. Try a nether/end portal; confirm portal creation/use is canceled.
11. Confirm `/kill`, `/summon`, `/minecraft:kill`, `/minecraft:give` and `/minecraft:setblock` stay blocked. Check the two campus commands below.
12. Test pistons, saplings, mushrooms, vines, bamboo, fluids, and dispensers on the border; confirm no cross-plot changes.

## Personal campus commands

1. On your own campus, try `/give @s bricks 16`. Confirm that you receive 16 bricks. Try another name, `@a`, or more than one stack and confirm no items are added.
2. Stand under open sky and use `/setblock ~ ~2 ~ glass keep`. Confirm a second command with `stone keep` leaves the glass in place. Use `/campus undo` within 15 seconds to restore the space.
3. Confirm the command cannot replace a chest, place a command block, load a remote chunk or edit outside the campus.
4. Invite a friend who can build. Confirm both commands are unavailable to the guest, then work on the guest's own campus. Verify both are unavailable in the hub and in each minigame.

## Camera and submission

1. Hold Capture Camera View (Ender Eye) and repeatedly right-click; confirm exactly one view is saved, no GUI opens, and no spyglass zoom occurs.
2. Save views into explicit slots 1, 2, and 3. Confirm a populated slot offers preview, replace, and remove controls, with confirmation before replacement or removal.
3. Run `/camera list`, then `/camera remove 2` and save a replacement into slot 2.
4. Preview a saved slot; confirm it begins at the exact saved eye viewpoint, yaw, and pitch without shifting vertically into a block. Confirm it displays `Previewing camera slot …` as a title plus a persistent status bar.
5. While previewing, try walking, flying, sneaking, swimming, gliding, and rotating the view; confirm both position and angle remain continuously locked and camera markers are hidden.
6. Confirm Exit Camera Preview is automatically selected. Use it with a right-click, preview again, then use it with a left-click; confirm both return and restore the owner hotbar. Repeat as a visitor and verify `/camera exit` also returns safely.
7. As the entry owner, preview a camera and confirm the Remove This Camera item appears and requires confirmation. As a visitor, confirm that removal item and all removal actions are absent/denied.
8. Confirm each camera has a floating eye and label. Left-click and right-click the
   marker; confirm both enter its locked preview and show its camera number. Fly
   outside the editable building area, save an exterior view, and confirm preview
   and return work while block editing remains blocked outside the build boundary.
9. Run `/entry title <title>`.
10. Run `/entry description <description>`.
11. Open Entry Controls, choose Submit Entry, then Confirm Submission. Title and
    description are optional; at least one camera is required. Confirm the entry locks immediately.
12. Confirm the entry changes to Spectator Mode for both team members.
13. Confirm reset/delete/switch/title/description/camera/team changes are rejected while submitted.
14. Run `/entry unlock` and confirm building resumes.

## Persistence and restart

1. Stop the server normally.
2. Start it again.
3. Login with the same nickname/password.
4. Confirm both entries, team members, title, description, camera poses, submission state, plots, and private People worlds persist.
5. Confirm the checksum-pinned Hill exhibition hub and three Player category guides load without duplicates.
6. Confirm `/hub` arrives safely at `70.5, 66.1, 42.5`, facing south toward the category personnel.
7. Confirm Journey, Place, and People personnel stand at the block-centred anchors `70.5,67,70.5`, `70.5,75,70.5`, and `70.5,61,70.5`, respectively, and face the arrival point.

## Survival worldgen

1. Before first survival entry, confirm `world/datapacks` contains exactly Terralith, Terratonic, Structory, Structory Towers, Towns and Towers, Incendium Legacy, and Nullscape from `server-assets/survival-worldgen-manifest.tsv`.
2. Confirm no Tectonic zip is present.
3. Confirm `server.properties` has `level-seed=<seed>` and `difficulty=normal`, `plugins/Hill175/config.yml` has the same installer-managed `survival.seed`, and `assets/survival-worldgen/survival-seed.txt` exists outside Git.
4. Confirm `plugins/Chunky-Bukkit-1.5.3.jar` is installed and that no other Chunky jar is present. Do not start pregeneration during this smoke pass.
5. If a first primary-world transition archive exists, confirm all archived non-survival custom dimensions from every namespace were restored under `world/dimensions`, while `minecraft:hill_survival`, `minecraft:hill_survival_nether`, `minecraft:hill_survival_the_end`, `minecraft:overworld`, `minecraft:the_nether`, and `minecraft:the_end` were not copied from the archive.
6. Confirm archived primary-root `players/`, `playerdata/`, `data/`, `stats/`, and `advancements/` were copied back into `world/` when present, while old `level.dat`, `session.lock`, and old `datapacks` were not copied.
7. Confirm the primary `world` loads; players have no route into it.
8. Confirm `/datapack list` shows the seven selected packs as enabled.
9. Generate Overworld, Nether, and End chunks; then check `logs/latest.log` for datapack parse errors, registry failures, structure-set warnings, and watchdog stalls.
10. Use `/locate structure` for at least one Structory, Structory Towers, and Towns and Towers structure.
11. Confirm normal survival consequences: mob spawning, damage, hunger, inventory drops on death, fire, explosions, terrain damage, and PvP.
12. Record whether a 4000-block pregeneration pass is needed after this smoke test; do not pregen before the datapack stack is verified.
