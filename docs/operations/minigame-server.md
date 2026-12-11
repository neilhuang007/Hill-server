# Campus minigames on mctest

Players open the **Minigames** guide in the hub, or use `/play`. The default maps are built from the school server’s current **approved blueprint**. At startup Hill reads `plugins/Hill175/blueprint/current.properties`, opens that revision’s immutable export, and creates a separate full-scale campus world for each of the six games. All play areas are in the Athey–Wendell neighborhood. Each world keeps the original buildings, roads, fields, paths and terrain at their original coordinates and scale. Gameplay never changes the blueprint or a student campus. The startup log reports which revision was used. Restart after a blueprint approval to pick up its architecture. Parkour can also use a newer published campus as described below.

## Games and maps

| Game | Hill venue | Round owner |
|---|---|---|
| TNT Run | The crumbling courts beside Athey and Wendell (`AtheyQuad`, `WendellQuad`) | [TNTRun_reloaded](https://github.com/steve4744/TNTRun) |
| TNT Jump | The Athey and Wendell jump courts (`AtheySteps`, `WendellSteps`), with gold launch plates | TNTRun_reloaded and [JumpPad](https://modrinth.com/plugin/jumppad) |
| Spleef | Snow decks outside Wendell (`WendellSnow`) | [Spleef_reloaded](https://github.com/steve4744/Spleef) |
| Block Party | The outdoor Winter Ball beside Athey (`AtheyWinterBall`) | [BlockParty](https://hangar.papermc.io/Barras/BlockParty) |
| Parkour | The Athey–Wendell Rooftop Run: a marked climb around the buildings and across their roofs | [Parkour](https://github.com/A5H73Y/Parkour) |
| F1 Boat Racing | The Athey–Wendell ice circuit: downhill on campus pavement and around Alumni Chapel | Hill175; no racing plugin required |

**Parkour** starts solo. From Athey’s north approach, climb the masonry ledges to the roof ridge, descend toward Ryan Library, then cross Wendell’s roof to the south lawn. The harder line uses the buildings themselves as landings, with added ledges where needed. Look for sparks over the next landing and use the checkpoints to recover from missed corners or sprint jumps. For a group game, an open countdown takes players directly. Otherwise they wait in the hub; the action bar shows their queue and the red **Leave Queue** dye lets them leave. When at least two players are ready, Hill sends them to a free arena together. Players can use `/leave` to exit a queue or round. The hub restores their kit and offers **Play Again** after a game.

**F1 Boat Racing** (`/play f1_boats`) seats two to six drivers. At lights out, follow the descent from Wendell. Pass the Gym Descent, Alumni Chapel, Athey Dining and Quadrivium gates in order, then cross the line in the race direction. First to finish three laps wins. Packed and blue ice replace the road surface at its original block elevations. Low clear-glass rails follow the curb, with extra height on bends and exposed sections rather than a square world border, and race boats get a small step up at uphill ice edges. The main ice line stays open beside the optional water lanes and bubble columns. Crossing a marked spray plate briefly obscures other active drivers’ vision. Dismounting retires the driver.

## Parkour map selection

Parkour compares the approved export’s base map version with the prepared campus folders `world-templates/hill_people_template/` and `world-templates/hill_parkour_template/`. For the `campus-context-vN-2x` series it takes the highest numeric V number; on a tie it retains the approved export, including accepted school edits. Unknown campus series continue to use their approved export. Paper logs `Parkour campus source:` with the selected revision, the managed copy’s `hill175-game-copy.txt` records the choice, and the course welcome message shows the campus version to the player.

For a local playtest on the newest school map, use the revision selected in `server-assets/shared-campus-source.json`. With the campus authoring workspace available, run `python3 ops/stage-campus-draft.py --output <paper>/world-templates/hill_parkour_template` into a new directory; omitting `--draft` selects the release recorded in that file. Alternatively stage the prepared Java map from its deployment packet (not the web-map ZIP). Keep `hill-campus-template.yml` and `region/` directly inside the template and restart Paper. There is no need to change the blueprint pointer or recreate student worlds. The other five games continue to use the approved export.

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
