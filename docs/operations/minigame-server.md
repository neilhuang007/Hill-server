# Campus minigames on mctest

Players open the **Minigames** guide in the hub, or use `/play`. The default maps are built from the school server’s current **approved blueprint**. At startup Hill reads `plugins/Hill175/blueprint/current.properties`, opens that revision’s immutable export, and creates a separate full-scale campus world for each of the six games. All play areas are on the Hill campus, mostly around Athey and Wendell. Each world keeps the original buildings, roads, fields, paths and terrain at their original coordinates and scale. Gameplay never changes the blueprint or a student campus. The startup log reports which revision was used. Restart after a blueprint approval to pick up its architecture. Parkour and the Hill Grand Prix use a private copy of the newest published campus, as described below.

## Games and maps

| Game | Hill venue | Round owner |
|---|---|---|
| TNT Run | The crumbling courts beside Athey and Wendell (`AtheyQuad`, `WendellQuad`) | [TNTRun_reloaded](https://github.com/steve4744/TNTRun) |
| TNT Jump | The Athey and Wendell jump courts (`AtheySteps`, `WendellSteps`), with gold launch plates | TNTRun_reloaded and [JumpPad](https://modrinth.com/plugin/jumppad) |
| Spleef | Snow decks outside Wendell (`WendellSnow`) | [Spleef_reloaded](https://github.com/steve4744/Spleef) |
| Block Party | The outdoor Winter Ball beside Athey (`AtheyWinterBall`) | [BlockParty](https://hangar.papermc.io/Barras/BlockParty) |
| Parkour | Hill Rooftop Run: a medium-difficulty route from the Quad over Athey’s porch and roofs, through the garden, and up the Alumni Chapel to its tower | [Parkour](https://github.com/A5H73Y/Parkour) |
| Hill Grand Prix (`/play f1_boats`, formerly F1 Boat Racing) | Three laps of ice through the V79 campus, from Athey’s north lawn past the Quad, Hunt Hill, the Center for the Arts, the Bubble Tower and the Wendell Skyway | Hill175; no racing plugin required |

**Hill Rooftop Run** (`/play parkour`) starts solo and takes about four to six minutes across nine checkpoints. Start on the Quad in front of the Athey Academic Center, climb the stepped brick planters and ivy up the entrance porch, and cross the spruce renovation scaffold to the cornice. Follow Athey’s ridge over the brick chimneys and copper vents to the new cupola, then run west along the chimney stacks. Descend the iron fire escape on the gable end, cross the garden past its gate piers, hedges, pergola and wall, and climb the Alumni Chapel’s buttresses and granite pinnacles to finish on top of the chapel tower’s stair turret. Sparks mark the next landings. Falling below the current section, or straying far from the route, returns the player to the last checkpoint, and the **Back to checkpoint** compass in the hotbar does the same on demand. There is no fall damage.

**Hill Grand Prix** (`/play f1_boats`) seats one to six drivers, so a solo time trial works. The first join starts a 12-second countdown, and joining closes three seconds before the start. Five F1-style start lights come on one per second and go out at the start, when drivers board their boats on the grid. The race is three laps. Gates run in order: Chapel Hairpin, Quad, Hunt Hill, Center for the Arts, CFTA Field, Bubble Tower, Wendell Skyway, Ryan Library, then Start / Finish. Boost pads sit in three lanes, and the lit blue-ice lane cycles. DRS zones add speed when a driver is within about a second of the car ahead at the detection point. Bubble pools launch boats off the track, and the Bubble Tower lifts them to the skyway. Landing after a drop keeps momentum. Leaving the track, or falling out of the boat, returns the driver to the last gate passed in a new boat; `/leave` retires. The first driver to finish three laps wins, the others have 60 seconds to finish, and the race times out after 12 minutes. The action bar shows lap, lap time, position, next gate, best lap, DRS and BOOST.

Both courses are generated offline. The Parkour course is `src/main/resources/minigames/parkour-v4.tsv.gz`, built against `campus-context-v79-2x` and run in the private campus copy `hill175_campus_parkour`. The Grand Prix course is `src/main/resources/minigames/grand-prix-v4.tsv.gz`, built against the same template and installed once into `hill175_campus_grand_prix`. Hill builds that world from the newest published campus template, `world-templates/hill_people_template` or `world-templates/hill_parkour_template`, and checks anchor blocks before installing. Older course files, such as `hill175_athey_wendell_v3` in the Parkour plugin folder, are no longer used. For a group game, an open countdown takes players directly. Otherwise they wait in the hub; the action bar shows their queue and the red **Leave Queue** dye lets them leave. When at least two players are ready, Hill sends them to a free arena together. The hub restores their kit and offers **Play Again** after a game.

## Parkour map selection

Parkour compares the approved export’s base map version with the prepared campus folders `world-templates/hill_people_template/` and `world-templates/hill_parkour_template/`. For the `campus-context-vN-2x` series it takes the highest numeric V number; on a tie it retains the approved export, including accepted school edits. Unknown campus series continue to use their approved export. Paper logs `Parkour campus source:` with the selected revision, the managed copy’s `hill175-game-copy.txt` records the choice, and the course welcome message shows the campus version to the player. The Grand Prix copy follows the same newest-template choice, but it refuses a campus revision other than the one its course was generated against.

For a local playtest on the newest school map, use the revision selected in `server-assets/shared-campus-source.json`. With the campus authoring workspace available, run `python3 ops/stage-campus-draft.py --output <paper>/world-templates/hill_parkour_template` into a new directory; omitting `--draft` selects the release recorded in that file. Alternatively stage the prepared Java map from its deployment packet (not the web-map ZIP). Keep `hill-campus-template.yml` and `region/` directly inside the template and restart Paper. There is no need to change the blueprint pointer or recreate student worlds. Parkour and the Hill Grand Prix follow this copy rule; the other four games continue to use the approved export.

## Deploy

1. Build and push the reviewed release following the [deployment guide](deployment.md).
2. Run `./ops/deploy-mctest.ps1` from the school network. Add `-SkipLobby -SkipBedrockPack` if those assets are already current. The built-in games need **no map upload**: the server supplies its own approved export and building catalog.
3. Check the journal for `Preparing Hill minigames from approved blueprint revision` followed by `Minigame arena ready in the hub server.` If an arena is unavailable, check the reported source revision, its catalog/region files and the installed game plugins.

Use the **full manual update** when upgrading from the old maps. It installs the [pinned plugin jars](../../server-assets/minigames/plugins.json), [arena definitions](../../server-assets/minigames/arenas) and [plugin settings](../../server-assets/minigames/settings). TNTRun and Spleef save their arenas when Paper stops, so the installer applies the definitions **after** shutdown and keeps replaced files under `assets/deploy-backups/<time>/minigames`. The nightly jar-only update cannot install changed arena definitions.

On the first start, allow disk space for six full campus copies. Run the full manual update when adopting these courts so the upstream plugins receive their new spawn, floor and elimination coordinates. When the approved revision or layout version changes, Hill stages a fresh copy and retains the previous managed world under `replaced-worlds/`. The old island course, standalone circuit and templates are left on disk. Built-in games use new names, never the former stock maps. If you previously set `minigames.arenas.<game>` to old arena IDs, remove that override to use the Hill defaults. For a separately managed custom arena, list its template world name in `minigames.template-worlds` and deploy its definition. The optional `-MinigameMaps DIR` uploads custom template folders (each needs `level.dat` and `region/`).

## Local Paper server

Use a local runtime with an initialized blueprint. Build the Hill jar, copy it to the stopped runtime’s `plugins/` folder, and install the arena plugins and data:

```
python3 ops/install-minigame-plugins.py --offline --plugins <paper>/plugins
python3 ops/install-minigame-data.py --runtime <paper>
```

Start Paper and open the guide after signing in. The [smoke bot](../../ops/README.md) can exercise queueing, entry and return; for example, run `node ops/smoke-minigames.mjs "F1 Boat Racing" 2 leave` against the local server. Set `HILL175_SMOKE_HUB_PORT` if needed.

For a one-person multiplayer playtest, start `node ops/minigame-practice-bot.cjs` in another terminal with `HILL175_SMOKE_HUB_PORT` set to the local Paper port. Join a game’s queue and `HillSmoke` will take the second seat. Parkour does not need a partner. Stop the bot with Ctrl+C and stop Paper by entering `stop` in its console.

To disable minigames, set `minigames.enabled: false` in `plugins/Hill175/config.yml` and restart. Existing world data is kept.
