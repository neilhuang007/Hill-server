# Campus minigames on mctest

The school Paper server hosts the hub and the minigame world, `hill175_arenas`. Players sign in through the usual Java or Bedrock connection and open the **Minigames** guide in the hub. `minigames.enabled` defaults to `true` in `plugins/Hill175/config.yml` and applies to first visits as well as returning players.

1. Build and push the release following the [deployment guide](deployment.md). Gradle fetches the four published Paper plugins named in the [pinned manifest](../../server-assets/minigames/plugins.json), verifies their SHA256 hashes and puts the JARs in `runtime/minigame-libs`.
2. From a Windows workstation on the school network, run `./ops/deploy-mctest.ps1 -SkipLobby -SkipBedrockPack` when the existing lobby and pack are current. Full manual and nightly updates use `ops/install-minigame-plugins.py --offline` to install the verified dependencies into the live Paper `plugins` directory before restarting. The nightly `--check` action builds and previews without installing into the live directory or restarting Paper. The older `-EnableMinigames` switch remains accepted.
3. Verify that the hub journal shows `Minigame arena ready in the hub server.` and Paper's `Done` message. Sign in, use the **Minigames** guide and start a round with two players. Verify that both return to the hub with their original inventories.

The installer preserves operator settings, plugin data and worlds. If it finds a different release or two copies of a required plugin, it stops before the restart so the existing installation can be reviewed. Each game adapter registers the locations and settings needed by Hill's arenas with its published plugin.

## Installed plugins

* **MiniGames Core 1.0.0** by YourS4nty runs Spleef and both TNT modes. Its Spleef arena uses a snow disc, and its TNT Run arena uses three layers of disappearing wool. [Release](https://github.com/YourS4nty/MiniGames-Core/releases/tag/V1.0) and [MIT license](https://github.com/YourS4nty/MiniGames-Core/blob/main/LICENSE)
* **JumpPad 1.1.1** handles the launch when a player steps on a pressure plate in TNT Jump. Hill supplies the TNT board and removes each primed TNT entity before it can explode. [Release and MIT license](https://modrinth.com/plugin/jumppad/version/1.1.1)
* **BlockParty** by Barras runs its music, color changes, and increasingly short reaction windows on Hill's dance floor. The Hangar release is listed as 1.1.3 and its JAR identifies itself as 1.2.1. [Release](https://hangar.papermc.io/Barras/BlockParty/versions/1.1.3) and [MIT license](https://github.com/BarrasMan/BlockParty/blob/main/LICENSE)
* **Parkour 7.2.8** manages race sessions, ordered checkpoints, and the finish. The course uses the first ten levels of Parkour Masters by Nordic_Studios under its own MIT license. [Parkour plugin and MIT license](https://github.com/A5H73Y/Parkour) and [course attribution and license](../../src/main/resources/minigames/parkour/NOTICE.txt)

## Existing dedicated installation

After a successful full hub deployment, the updater checks the current hub invocation and retires the recognized former `hill175-minigames.service` with systemd. The service file, former runtime at `~/hill175-minigames`, admission records and world data are kept. If the generated hub drop in matches the previous installer, the updater archives it as `minigames.conf.retired`. A Bedrock only update leaves the previous service alone.

## Local Java smoke test

Build the Hill JAR, then run `python3 ops/install-minigame-plugins.py --offline --plugins /path/to/test/plugins` for the local Paper fixture. Run the development hub on loopback with Java port `25961`. Provide a test campus and place the **Minigames** guide near hub spawn in the fixture's `hill-world.yml`. After preparing the [smoke bot](../../ops/README.md), run `node ops/smoke-minigames.mjs`. The test uses disposable players to exercise the selector, queue, arena rounds and returns on the same connection. Set `HILL175_SMOKE_BOT_ROOT` or `HILL175_SMOKE_HUB_PORT` to use a different bot installation or Java port.

For solo testing, start the local practice partner with `node ops/minigame-practice-bot.cjs` and join a queue from your own client. `HillTestBot` supplies the second player. The partner uses the same port and bot library settings as the smoke test and keeps its development password in the local runtime folder.

## Disable minigames

Set `minigames.enabled` to `false` in `plugins/Hill175/config.yml` and restart the hub. Existing world data remains available.
